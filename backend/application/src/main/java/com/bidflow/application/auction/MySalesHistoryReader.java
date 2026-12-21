package com.bidflow.application.auction;

import java.time.Instant;
import java.util.List;

public interface MySalesHistoryReader {
    List<Entry> find(String sellerId, State state, AuctionHistoryPosition after, Instant now, int limit);

    enum State {
        SCHEDULED, ACTIVE, FINALIZING, SOLD, UNSOLD, CANCELLED
    }

    record Entry(AuctionHistoryPosition position, String title, boolean hasThumbnail, State state,
                 long currentPrice, Long finalPrice, Instant endsAt) {}
}
