package com.bidflow.runtime.trade.dto;

import java.time.Instant;
import java.util.UUID;

public record TradeDetailsResponse(
        UUID auctionId,
        String title,
        long finalPrice,
        Instant soldAt,
        String role,
        String status,
        Instant sellerConfirmedAt,
        Instant buyerConfirmedAt,
        Instant completedAt,
        boolean hasThumbnail) {}
