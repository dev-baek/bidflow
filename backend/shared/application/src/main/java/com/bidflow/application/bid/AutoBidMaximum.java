package com.bidflow.application.bid;

import com.bidflow.domain.bid.WonAmount;

import java.util.UUID;

/** Durable automatic-bid configuration needed to rebuild the Redis sorted set. */
public record AutoBidMaximum(UUID auctionId, String bidderId, long maximum) {
    public AutoBidMaximum {
        WonAmount.require(maximum);
        if (auctionId == null || bidderId == null || bidderId.isBlank()) {
            throw new IllegalArgumentException("auctionId, bidderId and maximum are required");
        }
    }
}
