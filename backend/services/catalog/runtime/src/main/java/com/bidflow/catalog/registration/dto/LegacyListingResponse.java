package com.bidflow.catalog.registration.dto;

import java.util.UUID;

public record LegacyListingResponse(UUID productId, UUID auctionId, String status) {}
