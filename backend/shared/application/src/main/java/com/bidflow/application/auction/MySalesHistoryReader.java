package com.bidflow.application.auction;

import java.time.Instant;
import java.util.List;

public interface MySalesHistoryReader {
    List<AuctionListingHistory> find(String sellerId, AuctionListingHistory.State state, AuctionHistoryPosition after,
                                     Instant now, int limit);
}
