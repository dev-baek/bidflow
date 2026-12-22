package com.bidflow.application.auction;

import java.time.Instant;

public record AuctionListingHistory(AuctionHistoryPosition position, String title, boolean hasThumbnail, State state,
                                    long currentPrice, Long finalPrice, Instant endsAt) {
    public enum State {
        SCHEDULED, ACTIVE, FINALIZING, SOLD, UNSOLD, CANCELLED
    }
}
