package com.bidflow.runtime;

import com.bidflow.application.auction.MyBidHistoryReader;
import com.bidflow.application.auction.MyBidHistoryReader.Entry;
import com.bidflow.application.auction.MyBidHistoryReader.Position;
import com.bidflow.application.auction.MyBidHistoryReader.State;
import com.bidflow.application.bid.BidKind;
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
class MyBidHistoryController {
    private static final int PAGE_SIZE = 20;
    private final MyBidHistoryReader history;
    private final Clock clock;

    MyBidHistoryController(MyBidHistoryReader history, Clock clock) {
        this.history = history;
        this.clock = clock;
    }

    @GetMapping("/api/v1/me/bids")
    ResponseEntity<?> get(Principal viewer, @RequestParam(required = false) String state,
                          @RequestParam(required = false) String cursor) {
        State filter;
        Position after;
        try {
            filter = state == null ? null : State.valueOf(state);
            after = cursor == null ? null : decode(cursor);
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(new Error("INVALID_BID_HISTORY_QUERY"));
        }

        List<Entry> rows = history.find(viewer.getName(), filter, after, clock.instant(), PAGE_SIZE + 1);
        boolean hasMore = rows.size() > PAGE_SIZE;
        List<Entry> visible = hasMore ? rows.subList(0, PAGE_SIZE) : rows;
        String nextCursor = hasMore ? encode(visible.getLast().position()) : null;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Response(visible.stream().map(Item::from).toList(), nextCursor));
    }

    private static String encode(Position position) {
        return position.createdAt() + "~" + position.auctionId();
    }

    private static Position decode(String cursor) {
        if (cursor.length() > 80) throw new IllegalArgumentException("Invalid history cursor");
        String[] parts = cursor.split("~", -1);
        if (parts.length != 2) throw new IllegalArgumentException("Invalid history cursor");
        Position position = new Position(Instant.parse(parts[0]), UUID.fromString(parts[1]));
        if (!encode(position).equals(cursor) || !parts[0].matches("[0-9]{4}-.*")) {
            throw new IllegalArgumentException("Invalid history cursor");
        }
        return position;
    }

    record Response(List<Item> items, String nextCursor) {}
    record Error(String code) {}

    record Item(UUID auctionId, String title, boolean hasThumbnail, State state, BidKind lastBidKind, long lastSubmittedAmount,
                long currentPrice, Long finalPrice, Instant endsAt) {
        static Item from(Entry entry) {
            return new Item(entry.position().auctionId(), entry.title(), entry.hasThumbnail(), entry.state(), entry.lastBidKind(),
                    entry.lastSubmittedAmount(), entry.currentPrice(), entry.finalPrice(), entry.endsAt());
        }
    }
}
