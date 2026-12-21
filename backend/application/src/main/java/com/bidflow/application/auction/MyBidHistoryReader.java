package com.bidflow.application.auction;

import com.bidflow.application.bid.BidKind;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface MyBidHistoryReader {
    List<Entry> find(String bidderId, State state, Position after, Instant now, int limit);

    enum State {
        LEADING, OUTBID, FINALIZING, WON, LOST, UNSOLD, CANCELLED
    }

    record Position(Instant createdAt, UUID auctionId) {}

    record Entry(Position position, String title, boolean hasThumbnail, State state, BidKind lastBidKind, long lastSubmittedAmount,
                 long currentPrice, Long finalPrice, Instant endsAt) {}
}
