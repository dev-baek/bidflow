package com.bidflow.adapters.persistence;

import com.bidflow.application.auction.AuctionHistoryPosition;
import com.bidflow.application.auction.MySalesHistoryReader;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcMySalesHistoryReader implements MySalesHistoryReader {
    private final JdbcTemplate jdbc;

    public JdbcMySalesHistoryReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Entry> find(String sellerId, State state, AuctionHistoryPosition after, Instant now, int limit) {
        Timestamp at = Timestamp.from(now);
        Timestamp before = after == null ? null : Timestamp.from(after.createdAt());
        String filter = state == null ? null : state.name();
        return jdbc.query("""
                with activity as (
                    select a.auction_id, a.created_at, a.product_id, p.title, a.current_price, r.final_price, a.ends_at,
                           p.status = 'PUBLISHED' and a.status <> 'CANCELLED' as public_image,
                           p.catalog_has_thumbnail,
                           case
                               when a.status = 'CANCELLED' then 'CANCELLED'
                               when a.status = 'ENDED' then r.outcome
                               when a.ends_at <= ? then 'FINALIZING'
                               when a.starts_at > ? and a.status = 'SCHEDULED' then 'SCHEDULED'
                               else 'ACTIVE'
                           end as state
                    from auction a
                    join product p on p.product_id = a.product_id
                    left join auction_result r on r.auction_id = a.auction_id
                    where a.seller_id = ?
                      and (cast(? as timestamptz) is null or (a.created_at, a.auction_id) < (?, ?))
                ), page as (
                    select * from activity
                    where (cast(? as text) is null or state = ? or state is null)
                    order by created_at desc, auction_id desc
                    limit ?
                )
                select page.*,
                       (public_image and coalesce(catalog_has_thumbnail, exists (
                           select 1 from product_image i where i.product_id = page.product_id
                       ))) as has_thumbnail
                from page
                order by created_at desc, auction_id desc
                """, (row, index) -> {
                    String status = row.getString("state");
                    if (status == null) throw new IllegalStateException("Ended auction has no final result");
                    return new Entry(
                            new AuctionHistoryPosition(row.getTimestamp("created_at").toInstant(), row.getObject("auction_id", UUID.class)),
                            row.getString("title"), row.getBoolean("has_thumbnail"), State.valueOf(status),
                            row.getLong("current_price"), row.getObject("final_price", Long.class),
                            row.getTimestamp("ends_at").toInstant());
                }, at, at, sellerId, before, before, after == null ? null : after.auctionId(), filter, filter, limit);
    }
}
