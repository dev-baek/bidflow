package com.bidflow.application.auction;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public interface AuctionWatchlist {
    List<AuctionListingHistory> find(String subject, AuctionListingHistory.State state, AuctionHistoryPosition after,
                                     Instant now, int limit);

    Set<UUID> savedAmong(String subject, List<UUID> ids);

    boolean save(String subject, UUID auctionId, Instant now);

    void remove(String subject, UUID auctionId);
}
