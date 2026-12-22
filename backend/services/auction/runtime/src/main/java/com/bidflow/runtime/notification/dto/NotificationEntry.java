package com.bidflow.runtime.notification.dto;

import java.time.Instant;
import java.util.UUID;

public record NotificationEntry(
        UUID id, UUID auctionId, String title, String kind, Instant occurredAt, Instant endsAt, Instant readAt) {}
