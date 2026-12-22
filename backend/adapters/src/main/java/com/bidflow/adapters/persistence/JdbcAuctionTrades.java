package com.bidflow.adapters.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcAuctionTrades {
    private static final String SOLD_PARTICIPANT = """
            a.auction_id=? and a.status='ENDED' and r.outcome='SOLD' and a.seller_id<>r.winner_id
            and ? in (a.seller_id, r.winner_id)
            """;
    private static final String DETAILS = """
            a.auction_id, p.title, r.final_price, r.determined_at,
            t.seller_confirmed_at, t.buyer_confirmed_at, t.completed_at,
            (p.status='PUBLISHED' and coalesce(p.catalog_has_thumbnail, exists (
                select 1 from product_image i where i.product_id=p.product_id
            ))) as has_thumbnail
            """;
    private final JdbcTemplate jdbc;

    public JdbcAuctionTrades(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public enum Role { SELLER, BUYER }
    public enum HistoryState { PENDING, COMPLETED }
    public enum Status { AWAITING_BOTH, AWAITING_YOU, AWAITING_OTHER, COMPLETED }

    public record Trade(UUID auctionId, String title, long finalPrice, Instant soldAt, Role role,
                        Instant sellerConfirmedAt, Instant buyerConfirmedAt, Instant completedAt, boolean hasThumbnail) {
        public Status status() {
            if (completedAt != null) return Status.COMPLETED;
            if (sellerConfirmedAt == null && buyerConfirmedAt == null) return Status.AWAITING_BOTH;
            boolean confirmed = role == Role.SELLER ? sellerConfirmedAt != null : buyerConfirmedAt != null;
            return confirmed ? Status.AWAITING_OTHER : Status.AWAITING_YOU;
        }
    }

    public Optional<Trade> find(UUID auction, String viewer) {
        return jdbc.query("select a.seller_id=? as seller, " + DETAILS + """
                from auction a join auction_result r using (auction_id)
                join product p on p.product_id=a.product_id
                left join auction_trade_confirmation t using (auction_id)
                where
                """ + SOLD_PARTICIPANT, row -> row.next() ? Optional.of(trade(row)) : Optional.empty(), viewer, auction, viewer);
    }

    public List<Trade> history(String viewer, Role role, HistoryState state, Instant before, UUID beforeAuction, int limit) {
        String side = role == null ? null : role.name();
        String filter = state == null ? null : state.name();
        Timestamp cursor = before == null ? null : Timestamp.from(before);
        return jdbc.query("""
                with owned as (
                    select auction_id, true as seller from auction
                    where seller_id=? and status='ENDED' and (cast(? as text) is null or ?='SELLER')
                    union all
                    select auction_id, false as seller from auction_result
                    where winner_id=? and outcome='SOLD' and (cast(? as text) is null or ?='BUYER')
                )
                select owned.seller,
                """ + DETAILS + """
                from owned join auction a using (auction_id)
                join auction_result r using (auction_id)
                left join auction_trade_confirmation t using (auction_id)
                join product p on p.product_id=a.product_id
                where a.status='ENDED' and r.outcome='SOLD' and a.seller_id<>r.winner_id
                  and (cast(? as text) is null or (t.completed_at is not null)=(?='COMPLETED'))
                  and (cast(? as timestamptz) is null or (r.determined_at, a.auction_id)<(?,?))
                order by r.determined_at desc, a.auction_id desc limit ?
                """, (row, i) -> trade(row), viewer, side, side, viewer, side, side, filter, filter,
                cursor, cursor, beforeAuction, limit);
    }

    public boolean confirm(UUID auction, String viewer, Instant now) {
        Timestamp at = Timestamp.from(now);
        // A duplicate returns eligibility without modifying the row. Only the completion transition can emit notices.
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                with eligible as (
                    select a.auction_id, a.seller_id, r.winner_id, r.determined_at
                    from auction a join auction_result r using (auction_id)
                    where
                """ + SOLD_PARTICIPANT + """
                ), changed as (
                    insert into auction_trade_confirmation (auction_id, seller_confirmed_at, buyer_confirmed_at)
                    select auction_id, case when seller_id=? then greatest(determined_at, ?) end,
                           case when winner_id=? then greatest(determined_at, ?) end
                    from eligible
                    on conflict (auction_id) do update set
                        seller_confirmed_at=coalesce(auction_trade_confirmation.seller_confirmed_at, excluded.seller_confirmed_at),
                        buyer_confirmed_at=coalesce(auction_trade_confirmation.buyer_confirmed_at, excluded.buyer_confirmed_at)
                    where (auction_trade_confirmation.seller_confirmed_at is null and excluded.seller_confirmed_at is not null)
                       or (auction_trade_confirmation.buyer_confirmed_at is null and excluded.buyer_confirmed_at is not null)
                    returning auction_id, completed_at
                ), notified as (
                    insert into auction_notification (subject, source_event_id, auction_id, kind, occurred_at)
                    select recipient.subject, changed.auction_id, changed.auction_id, 'TRADE_COMPLETED', changed.completed_at
                    from changed join eligible using (auction_id)
                    cross join lateral (values (eligible.seller_id), (eligible.winner_id)) recipient(subject)
                    where changed.completed_at is not null
                    on conflict (subject, source_event_id, kind) do nothing
                )
                select exists (select 1 from eligible)
                """, Boolean.class, auction, viewer, viewer, at, viewer, at));
    }

    private static Trade trade(ResultSet row) throws SQLException {
        return new Trade(row.getObject("auction_id", UUID.class), row.getString("title"), row.getLong("final_price"),
                row.getTimestamp("determined_at").toInstant(), row.getBoolean("seller") ? Role.SELLER : Role.BUYER,
                instant(row.getTimestamp("seller_confirmed_at")), instant(row.getTimestamp("buyer_confirmed_at")),
                instant(row.getTimestamp("completed_at")), row.getBoolean("has_thumbnail"));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
