package com.bidflow.runtime;

import com.bidflow.application.auction.AuctionHistoryPosition;
import com.bidflow.application.auction.AuctionListingHistory;
import com.bidflow.application.auction.AuctionListingHistory.State;
import com.bidflow.application.auction.AuctionWatchlist;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me/watchlist")
class AuctionWatchlistController {
    private static final int PAGE_SIZE = 20;
    private static final int MAX_STATUS_IDS = 50;
    private final AuctionWatchlist watchlist;
    private final Clock clock;

    AuctionWatchlistController(AuctionWatchlist watchlist, Clock clock) {
        this.watchlist = watchlist;
        this.clock = clock;
    }

    @GetMapping
    ResponseEntity<?> get(Principal viewer, @RequestParam(required = false) String state,
                          @RequestParam(required = false) String cursor) {
        State filter;
        AuctionHistoryPosition after;
        try {
            filter = state == null ? null : State.valueOf(state);
            after = cursor == null ? null : AuctionHistoryCursor.decode(cursor);
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            return badRequest();
        }

        List<AuctionListingHistory> rows = watchlist.find(viewer.getName(), filter, after, clock.instant(), PAGE_SIZE + 1);
        boolean hasMore = rows.size() > PAGE_SIZE;
        List<AuctionListingHistory> visible = hasMore ? rows.subList(0, PAGE_SIZE) : rows;
        String nextCursor = hasMore ? AuctionHistoryCursor.encode(visible.getLast().position()) : null;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Page(visible.stream().map(Item::from).toList(), nextCursor));
    }

    @GetMapping("/status")
    ResponseEntity<?> status(Principal viewer, @RequestParam("auctionId") List<UUID> auctionIds) {
        if (auctionIds.size() > MAX_STATUS_IDS) return badRequest();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new SavedAuctions(watchlist.savedAmong(viewer.getName(), auctionIds)));
    }

    @PatchMapping("/{auctionId}")
    ResponseEntity<?> change(Principal viewer, @PathVariable UUID auctionId, @RequestBody Change request) {
        if (request.saved() == null) return badRequest();
        if (request.saved()) {
            if (!watchlist.save(viewer.getName(), auctionId, clock.instant())) {
                return ResponseEntity.status(404).cacheControl(CacheControl.noStore()).body(new Error("AUCTION_NOT_FOUND"));
            }
        } else {
            watchlist.remove(viewer.getName(), auctionId);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Change(request.saved()));
    }

    private ResponseEntity<Error> badRequest() {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(new Error("INVALID_WATCHLIST_REQUEST"));
    }

    record Change(Boolean saved) {}
    record SavedAuctions(Set<UUID> savedAuctionIds) {}
    record Error(String code) {}
    record Page(List<Item> items, String nextCursor) {}

    record Item(UUID auctionId, String title, boolean hasThumbnail, State state,
                long currentPrice, Long finalPrice, Instant endsAt) {
        static Item from(AuctionListingHistory entry) {
            return new Item(entry.position().auctionId(), entry.title(), entry.hasThumbnail(), entry.state(),
                    entry.currentPrice(), entry.finalPrice(), entry.endsAt());
        }
    }
}
