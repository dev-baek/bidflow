package com.bidflow.runtime.bid.request.dto;

import com.fasterxml.jackson.databind.JsonNode;

public record SubmitBidRequest(String bidKind, JsonNode amount) {}
