package com.bidflow.searchquery.web.dto;

import java.time.Instant;
import java.util.UUID;

public record SearchResultEntry(
        UUID productId,
        UUID auctionId,
        String title,
        String categoryId,
        boolean hasThumbnail,
        long currentPrice,
        String status,
        Instant endsAt) {}
