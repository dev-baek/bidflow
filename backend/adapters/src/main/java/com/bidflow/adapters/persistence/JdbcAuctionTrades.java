package com.bidflow.adapters.persistence;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcAuctionTrades {
    private static final String SOLD_PARTICIPANT = """
            a.auction_id=? and a.status='ENDED' and r.outcome='SOLD' and a.seller_id<>r.winner_id
            and ? in (a.seller_id, r.winner_id)
            """;
    private final JdbcTemplate jdbc;

    public JdbcAuctionTrades(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public enum Role { SELLER, BUYER }
    public enum Status { AWAITING_BOTH, AWAITING_YOU, AWAITING_OTHER, COMPLETED }

    public record Trade(UUID auctionId, String title, long finalPrice, Instant soldAt, Role role,
                        Instant sellerConfirmedAt, Instant buyerConfirmedAt, Instant completedAt) {
        public Status status() {
            if (completedAt != null) return Status.COMPLETED;
            if (sellerConfirmedAt == null && buyerConfirmedAt == null) return Status.AWAITING_BOTH;
            boolean confirmed = role == Role.SELLER ? sellerConfirmedAt != null : buyerConfirmedAt != null;
            return confirmed ? Status.AWAITING_OTHER : Status.AWAITING_YOU;
        }
    }

    public Optional<Trade> find(UUID auction, String viewer) {
        return jdbc.query("""
                select p.title, r.final_price, r.determined_at, a.seller_id=? as seller,
                       t.seller_confirmed_at, t.buyer_confirmed_at, t.completed_at
                from auction a join auction_result r using (auction_id)
                join product p on p.product_id=a.product_id
                left join auction_trade_confirmation t using (auction_id)
                where
                """ + SOLD_PARTICIPANT, row -> row.next() ? Optional.of(new Trade(auction,
                row.getString("title"), row.getLong("final_price"), row.getTimestamp("determined_at").toInstant(),
                row.getBoolean("seller") ? Role.SELLER : Role.BUYER, instant(row.getTimestamp("seller_confirmed_at")),
                instant(row.getTimestamp("buyer_confirmed_at")), instant(row.getTimestamp("completed_at"))))
                : Optional.empty(), viewer, auction, viewer);
    }

    public boolean confirm(UUID auction, String viewer, Instant now) {
        Timestamp at = Timestamp.from(now);
        // The unique auction row serializes opposite-side confirmations and preserves the first time for each side.
        return jdbc.update("""
                insert into auction_trade_confirmation (auction_id, seller_confirmed_at, buyer_confirmed_at)
                select a.auction_id,
                       case when a.seller_id=? then greatest(r.determined_at, ?) end,
                       case when r.winner_id=? then greatest(r.determined_at, ?) end
                from auction a join auction_result r using (auction_id)
                where
                """ + SOLD_PARTICIPANT + """
                on conflict (auction_id) do update set
                    seller_confirmed_at=coalesce(auction_trade_confirmation.seller_confirmed_at, excluded.seller_confirmed_at),
                    buyer_confirmed_at=coalesce(auction_trade_confirmation.buyer_confirmed_at, excluded.buyer_confirmed_at)
                """, viewer, at, viewer, at, auction, viewer) == 1;
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
