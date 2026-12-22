package com.bidflow.runtime;

import com.bidflow.application.bid.AuctionStateRecoveryService;
import com.bidflow.application.bid.AuctionStateRepository;
import com.bidflow.application.bid.DirectBidResult;
import com.bidflow.application.bid.DirectBidResultCode;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class ScheduledBidGate {
    private final JdbcTemplate jdbc;
    private final AuctionStateRepository states;
    private final AuctionStateRecoveryService recovery;
    private final Clock clock;

    ScheduledBidGate(JdbcTemplate jdbc, AuctionStateRepository states, AuctionStateRecoveryService recovery, Clock clock) {
        this.jdbc = jdbc;
        this.states = states;
        this.recovery = recovery;
        this.clock = clock;
    }

    Decision check(UUID auctionId) {
        // The consumer transaction holds this lock through settlement. Seller writes take the same row lock.
        var auction = jdbc.query("""
                select status, current_price, starts_at, ends_at, version from auction
                where auction_id = ? and status in ('SCHEDULED', 'CANCELLED')
                for no key update
                """, (row, idx) -> new Schedule(row.getString("status"), row.getLong("current_price"),
                row.getTimestamp("starts_at").toInstant(), row.getTimestamp("ends_at").toInstant(), row.getLong("version")),
                auctionId).stream().findFirst().orElse(null);
        Instant now = clock.instant();
        if (auction == null) return new Decision(now, null);
        if ("CANCELLED".equals(auction.status()) || !now.isBefore(auction.endsAt())) {
            return new Decision(now, auction.reject(DirectBidResultCode.AUCTION_ENDED));
        }
        if (now.isBefore(auction.startsAt())) {
            return new Decision(now, auction.reject(DirectBidResultCode.AUCTION_NOT_STARTED));
        }
        // Scheduled auctions may still have a Redis snapshot created before a seller edit.
        if (auction.version() > 1 && states.findByAuctionId(auctionId)
                .filter(state -> state.version() < auction.version()).isPresent()) {
            recovery.recover(auctionId, now);
        }
        return new Decision(now, null);
    }

    record Decision(Instant now, DirectBidResult rejection) {}

    private record Schedule(String status, long price, Instant startsAt, Instant endsAt, long version) {
        DirectBidResult reject(DirectBidResultCode code) {
            return new DirectBidResult(code, price, "", price, endsAt, version);
        }
    }
}
