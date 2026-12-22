package com.bidflow.runtime.bid.request.dto;

import java.util.UUID;

public record SubmitBidResponse(UUID bidRequestId, String status) {}
