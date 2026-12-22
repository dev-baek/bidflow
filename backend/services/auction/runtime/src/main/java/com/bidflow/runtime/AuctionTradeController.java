package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcAuctionTrades;
import com.bidflow.application.auction.AuctionHistoryPosition;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me")
class AuctionTradeController {
    private final JdbcAuctionTrades trades;
    private final MemberAccounts members;
    private final Clock clock;

    AuctionTradeController(JdbcTemplate jdbc, MemberAccounts members, Clock clock) {
        this.trades = new JdbcAuctionTrades(jdbc);
        this.members = members;
        this.clock = clock;
    }

    @GetMapping("/auctions/{auctionId}/trade")
    ResponseEntity<?> get(Principal viewer, @PathVariable UUID auctionId) {
        return response(trades.find(auctionId, viewer.getName()));
    }

    @PatchMapping("/auctions/{auctionId}/trade/confirmation")
    ResponseEntity<?> confirm(Principal viewer, @PathVariable UUID auctionId) {
        String subject = viewer.getName();
        if (trades.find(auctionId, subject).isEmpty()) return response(Optional.empty());
        return members.trade(subject, () -> response(trades.confirm(auctionId, subject, clock.instant())
                ? trades.find(auctionId, subject) : Optional.empty()));
    }

    @GetMapping("/trades")
    ResponseEntity<?> history(Principal viewer, @RequestParam(required = false) String role,
                              @RequestParam(required = false) String state, @RequestParam(required = false) String cursor) {
        JdbcAuctionTrades.Role side;
        JdbcAuctionTrades.HistoryState filter;
        AuctionHistoryPosition after;
        try {
            side = role == null ? null : JdbcAuctionTrades.Role.valueOf(role);
            filter = state == null ? null : JdbcAuctionTrades.HistoryState.valueOf(state);
            after = cursor == null ? null : AuctionHistoryCursor.decode(cursor);
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(new Error("INVALID_TRADE_HISTORY_QUERY"));
        }
        final int limit = 20;
        var rows = trades.history(viewer.getName(), side, filter, after == null ? null : after.createdAt(),
                after == null ? null : after.auctionId(), limit + 1);
        var visible = rows.size() > limit ? rows.subList(0, limit) : rows;
        String next = rows.size() > limit
                ? AuctionHistoryCursor.encode(new AuctionHistoryPosition(visible.getLast().soldAt(), visible.getLast().auctionId()))
                : null;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Page(visible.stream().map(Details::from).toList(), next));
    }

    private static ResponseEntity<?> response(Optional<JdbcAuctionTrades.Trade> trade) {
        return trade.<ResponseEntity<?>>map(value -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                Details.from(value)))
                .orElseGet(() -> ResponseEntity.status(404).cacheControl(CacheControl.noStore()).body(new Error("TRADE_NOT_FOUND")));
    }

    record Details(UUID auctionId, String title, long finalPrice, Instant soldAt, JdbcAuctionTrades.Role role,
                   JdbcAuctionTrades.Status status, Instant sellerConfirmedAt, Instant buyerConfirmedAt, Instant completedAt,
                   boolean hasThumbnail) {
        static Details from(JdbcAuctionTrades.Trade trade) {
            return new Details(trade.auctionId(), trade.title(), trade.finalPrice(), trade.soldAt(), trade.role(),
                    trade.status(), trade.sellerConfirmedAt(), trade.buyerConfirmedAt(), trade.completedAt(), trade.hasThumbnail());
        }
    }
    record Page(List<Details> items, String nextCursor) {}
    record Error(String code) {}
}
