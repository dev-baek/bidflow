package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcAuctionTrades;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me/auctions/{auctionId}/trade")
class AuctionTradeController {
    private final JdbcAuctionTrades trades;
    private final MemberAccounts members;
    private final Clock clock;

    AuctionTradeController(JdbcTemplate jdbc, MemberAccounts members, Clock clock) {
        this.trades = new JdbcAuctionTrades(jdbc);
        this.members = members;
        this.clock = clock;
    }

    @GetMapping
    ResponseEntity<?> get(Principal viewer, @PathVariable UUID auctionId) {
        return response(trades.find(auctionId, viewer.getName()));
    }

    @PatchMapping("/confirmation")
    ResponseEntity<?> confirm(Principal viewer, @PathVariable UUID auctionId) {
        String subject = viewer.getName();
        if (trades.find(auctionId, subject).isEmpty()) return response(Optional.empty());
        return members.trade(subject, () -> response(trades.confirm(auctionId, subject, clock.instant())
                ? trades.find(auctionId, subject) : Optional.empty()));
    }

    private static ResponseEntity<?> response(Optional<JdbcAuctionTrades.Trade> trade) {
        return trade.<ResponseEntity<?>>map(value -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                new Details(value.auctionId(), value.title(), value.finalPrice(), value.soldAt(), value.role(),
                        value.status(), value.sellerConfirmedAt(), value.buyerConfirmedAt(), value.completedAt())))
                .orElseGet(() -> ResponseEntity.status(404).cacheControl(CacheControl.noStore()).body(new Error("TRADE_NOT_FOUND")));
    }

    record Details(UUID auctionId, String title, long finalPrice, Instant soldAt, JdbcAuctionTrades.Role role,
                   JdbcAuctionTrades.Status status, Instant sellerConfirmedAt, Instant buyerConfirmedAt, Instant completedAt) {}
    record Error(String code) {}
}
