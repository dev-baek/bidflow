package com.bidflow.application.auction;

import com.bidflow.application.bid.BidKind;
import java.time.Instant;
import java.util.List;

public interface MyBidHistoryReader {
    List<Entry> find(String bidderId, State state, AuctionHistoryPosition after, Instant now, int limit);

    enum State {
        LEADING, OUTBID, FINALIZING, WON, LOST, UNSOLD, CANCELLED
    }

    record Entry(AuctionHistoryPosition position, String title, boolean hasThumbnail, State state, BidKind lastBidKind, long lastSubmittedAmount,
                 long currentPrice, Long finalPrice, Instant endsAt) {}
}
