package com.bidflow.runtime.seller.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;

public record UpdateAuctionRequest(JsonNode version, JsonNode startingPrice, Instant startsAt, Instant endsAt) {}
