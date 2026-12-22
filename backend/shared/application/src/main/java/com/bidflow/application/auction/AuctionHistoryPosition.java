package com.bidflow.application.auction;

import java.time.Instant;
import java.util.UUID;

public record AuctionHistoryPosition(Instant createdAt, UUID auctionId) {}
