package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcAuctionNotifications;
import com.bidflow.application.consumer.ConsumerEvent;
import com.bidflow.application.consumer.ConsumerEventProcessor;
import com.bidflow.event.EventContractValidator;
import com.bidflow.event.EventEnvelopeValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
class AuctionNotificationListener {
    private static final String GROUP = "auction-notifications";
    private static final Set<String> TYPES = Set.of("BidAccepted", "AuctionExtended", "AuctionEnded");
    private final EventEnvelopeJsonCodec codec;
    private final JdbcAuctionNotifications notifications;
    private final ConsumerEventProcessor events;
    private final Clock clock;

    AuctionNotificationListener(ObjectMapper mapper, JdbcAuctionNotifications notifications, ConsumerEventProcessor events, Clock clock) {
        this.codec = new EventEnvelopeJsonCodec(mapper);
        this.notifications = notifications;
        this.events = events;
        this.clock = clock;
    }

    @KafkaListener(topics = "bid-event", groupId = GROUP, properties = "auto.offset.reset=earliest")
    void consume(ConsumerRecord<String, String> record) {
        var event = codec.deserialize(record.value());
        if (event.eventType() == null || !TYPES.contains(event.eventType())) return;
        Instant now = clock.instant();
        try (var ignored = LogContext.kafka(event.correlationId(), record, GROUP, event.eventId().toString())) {
            if (!EventEnvelopeValidator.validate(event, now, Duration.ofMinutes(1), TYPES).isEmpty()
                    || !EventContractValidator.validate(record.topic(), record.key(), event).isEmpty()) {
                throw new IllegalArgumentException("invalid auction notification event");
            }
            UUID auction = UUID.fromString(event.payload().get("auctionId").toString());
            var receipt = new ConsumerEvent(GROUP, event.eventId(), record.topic(), record.partition(), record.offset(), now);
            events.processIfFirst(receipt, () -> {
                switch (event.eventType()) {
                    case "BidAccepted" -> {
                        if (event.payload().get("outbidSubject") instanceof String subject && !subject.isBlank() && subject.length() <= 128) {
                            notifications.outbid(event.eventId(), auction, event.occurredAt(), subject);
                        }
                    }
                    case "AuctionExtended" -> notifications.extended(event.eventId(), auction, event.occurredAt(),
                            Instant.parse(event.payload().get("extendedEndsAt").toString()));
                    case "AuctionEnded" -> notifications.ended(event.eventId(), auction, event.occurredAt());
                    default -> throw new IllegalStateException("unsupported auction notification event");
                }
            });
        }
    }
}
