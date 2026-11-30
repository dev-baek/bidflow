package com.bidflow.searchquery;

import java.time.Instant;
import java.util.UUID;

public record SearchListingItem(
        UUID productId,
        UUID auctionId,
        String title,
        String categoryId,
        boolean hasThumbnail,
        long currentPrice,
        String status,
        Instant endsAt
) {
}
