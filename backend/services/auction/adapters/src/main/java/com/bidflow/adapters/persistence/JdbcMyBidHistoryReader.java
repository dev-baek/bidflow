package com.bidflow.adapters.persistence;

import com.bidflow.application.auction.AuctionHistoryPosition;
import com.bidflow.application.auction.MyBidHistoryReader;
import com.bidflow.application.bid.BidKind;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcMyBidHistoryReader implements MyBidHistoryReader {
    private final JdbcTemplate jdbc;

    public JdbcMyBidHistoryReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Entry> find(String bidderId, State state, AuctionHistoryPosition after, Instant now, int limit) {
        return jdbc.query("""
                with participating as (
                    select distinct auction_id
                    from bid_ledger
                    where bidder_id = ? and decision = 'ACCEPTED'
                ), activity as (
                    select a.auction_id, a.created_at, p.title, a.current_price, r.final_price, a.ends_at,
                           (p.status = 'PUBLISHED' and a.status <> 'CANCELLED'
                            and coalesce(p.catalog_has_thumbnail, exists (
                                select 1 from product_image i where i.product_id = p.product_id
                            ))) as has_thumbnail,
                           case
                               when a.status = 'CANCELLED' then 'CANCELLED'
                               when a.status = 'ENDED' and r.outcome = 'UNSOLD' then 'UNSOLD'
                               when a.status = 'ENDED' and r.outcome = 'SOLD' then
                                   case when r.winner_id = ? then 'WON' else 'LOST' end
                               when a.status = 'ENDED' then null
                               when a.ends_at <= ? then 'FINALIZING'
                               when a.current_winner_id = ? then 'LEADING'
                               else 'OUTBID'
                           end as state
                    from participating own
                    join auction a on a.auction_id = own.auction_id
                    join product p on p.product_id = a.product_id
                    left join auction_result r on r.auction_id = a.auction_id
                    where (cast(? as timestamptz) is null or (a.created_at, a.auction_id) < (?, ?))
                ), page as (
                    select * from activity
                    where (cast(? as text) is null or state = ? or state is null)
                    order by created_at desc, auction_id desc
                    limit ?
                )
                select page.*, latest.requested_amount, latest.bid_kind
                from page
                join lateral (
                    select l.requested_amount, br.bid_kind
                    from bid_ledger l
                    join bid_request br on br.bid_request_id = l.bid_request_id
                    where l.auction_id = page.auction_id and l.bidder_id = ? and l.decision = 'ACCEPTED'
                    order by l.auction_version desc nulls last, l.decided_at desc, l.bid_request_id desc
                    limit 1
                ) latest on true
                order by page.created_at desc, page.auction_id desc
                """, (row, index) -> {
                    String status = row.getString("state");
                    if (status == null) throw new IllegalStateException("Ended auction has no final result");
                    return new Entry(
                            new AuctionHistoryPosition(row.getTimestamp("created_at").toInstant(), row.getObject("auction_id", UUID.class)),
                            row.getString("title"), row.getBoolean("has_thumbnail"), State.valueOf(status), BidKind.valueOf(row.getString("bid_kind")),
                            row.getLong("requested_amount"), row.getLong("current_price"),
                            row.getObject("final_price", Long.class), row.getTimestamp("ends_at").toInstant());
                }, bidderId, bidderId, Timestamp.from(now), bidderId,
                after == null ? null : Timestamp.from(after.createdAt()), after == null ? null : Timestamp.from(after.createdAt()),
                after == null ? null : after.auctionId(),
                state == null ? null : state.name(), state == null ? null : state.name(), limit, bidderId);
    }
}
