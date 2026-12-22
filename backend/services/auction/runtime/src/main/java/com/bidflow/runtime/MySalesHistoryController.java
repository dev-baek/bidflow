package com.bidflow.runtime;

import com.bidflow.application.auction.AuctionHistoryPosition;
import com.bidflow.application.auction.MySalesHistoryReader;
import com.bidflow.application.auction.AuctionListingHistory;
import com.bidflow.application.auction.AuctionListingHistory.State;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MySalesHistoryController {
    private static final int PAGE_SIZE = 20;
    private final MySalesHistoryReader history;
    private final Clock clock;

    MySalesHistoryController(MySalesHistoryReader history, Clock clock) {
        this.history = history;
        this.clock = clock;
    }

    @GetMapping("/api/v1/me/sales")
    ResponseEntity<?> get(Principal viewer, @RequestParam(required = false) String state,
                          @RequestParam(required = false) String cursor) {
        State filter;
        AuctionHistoryPosition after;
        try {
            filter = state == null ? null : State.valueOf(state);
            after = cursor == null ? null : AuctionHistoryCursor.decode(cursor);
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(new Error("INVALID_SALES_HISTORY_QUERY"));
        }

        List<AuctionListingHistory> rows = history.find(viewer.getName(), filter, after, clock.instant(), PAGE_SIZE + 1);
        boolean hasMore = rows.size() > PAGE_SIZE;
        List<AuctionListingHistory> visible = hasMore ? rows.subList(0, PAGE_SIZE) : rows;
        String nextCursor = hasMore ? AuctionHistoryCursor.encode(visible.getLast().position()) : null;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Response(visible.stream().map(Item::from).toList(), nextCursor));
    }

    record Response(List<Item> items, String nextCursor) {}
    record Error(String code) {}

    record Item(UUID auctionId, String title, boolean hasThumbnail, State state,
                long currentPrice, Long finalPrice, Instant endsAt) {
        static Item from(AuctionListingHistory entry) {
            return new Item(entry.position().auctionId(), entry.title(), entry.hasThumbnail(), entry.state(),
                    entry.currentPrice(), entry.finalPrice(), entry.endsAt());
        }
    }
}
