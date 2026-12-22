package com.bidflow.runtime.bid.history.dto;

import com.bidflow.application.auction.MyBidHistoryReader.State;
import com.bidflow.application.bid.BidKind;
import java.time.Instant;
import java.util.UUID;

public record BidHistoryEntry(
        UUID auctionId,
        String title,
        boolean hasThumbnail,
        State state,
        BidKind lastBidKind,
        long lastSubmittedAmount,
        long currentPrice,
        Long finalPrice,
        Instant endsAt) {}
