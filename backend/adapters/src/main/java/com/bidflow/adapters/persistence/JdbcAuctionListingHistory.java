package com.bidflow.adapters.persistence;

import com.bidflow.application.auction.AuctionHistoryPosition;
import com.bidflow.application.auction.AuctionListingHistory;
import com.bidflow.application.auction.AuctionListingHistory.State;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

final class JdbcAuctionListingHistory {
    enum Scope {
        SELLER("a.created_at", "", "a.seller_id"),
        WATCHLIST("w.saved_at", "join auction_watchlist w on w.auction_id = a.auction_id", "w.subject");

        private final String sortTime;
        private final String join;
        private final String owner;

        Scope(String sortTime, String join, String owner) {
            this.sortTime = sortTime;
            this.join = join;
            this.owner = owner;
        }
    }

    private final JdbcTemplate jdbc;
    private final Scope scope;

    JdbcAuctionListingHistory(JdbcTemplate jdbc, Scope scope) {
        this.jdbc = jdbc;
        this.scope = scope;
    }

    List<AuctionListingHistory> find(String subject, State state, AuctionHistoryPosition after, Instant now, int limit) {
        Timestamp at = Timestamp.from(now);
        Timestamp before = after == null ? null : Timestamp.from(after.createdAt());
        String filter = state == null ? null : state.name();
        return jdbc.query("""
                with activity as (
                    select a.auction_id, %1$s as sort_time, a.product_id, p.title, a.current_price, r.final_price, a.ends_at,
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
                    %2$s
                    join product p on p.product_id = a.product_id
                    left join auction_result r on r.auction_id = a.auction_id
                    where %3$s = ?
                      and (cast(? as timestamptz) is null or (%1$s, a.auction_id) < (?, ?))
                ), page as (
                    select * from activity
                    where (cast(? as text) is null or state = ? or state is null)
                    order by sort_time desc, auction_id desc
                    limit ?
                )
                select page.*,
                       (public_image and coalesce(catalog_has_thumbnail, exists (
                           select 1 from product_image i where i.product_id = page.product_id
                       ))) as has_thumbnail
                from page
                order by sort_time desc, auction_id desc
                """.formatted(scope.sortTime, scope.join, scope.owner), (row, index) -> {
                    String status = row.getString("state");
                    if (status == null) throw new IllegalStateException("Ended auction has no final result");
                    return new AuctionListingHistory(
                            new AuctionHistoryPosition(row.getTimestamp("sort_time").toInstant(), row.getObject("auction_id", UUID.class)),
                            row.getString("title"), row.getBoolean("has_thumbnail"), State.valueOf(status),
                            row.getLong("current_price"), row.getObject("final_price", Long.class),
                            row.getTimestamp("ends_at").toInstant());
                }, at, at, subject, before, before, after == null ? null : after.auctionId(), filter, filter, limit);
    }
}
