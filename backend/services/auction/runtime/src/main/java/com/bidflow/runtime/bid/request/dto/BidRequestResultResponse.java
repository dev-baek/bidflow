package com.bidflow.runtime.bid.request.dto;

import java.util.UUID;

public record BidRequestResultResponse(UUID bidRequestId, UUID auctionId, String status, String reason) {}
