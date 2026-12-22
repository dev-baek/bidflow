package com.bidflow.catalog;

import com.bidflow.application.outbox.OutboxEvent;
import com.bidflow.application.outbox.OutboxPublisher;
import com.bidflow.application.outbox.OutboxRepository;
import com.bidflow.event.EventEnvelope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("!catalog-aws | (catalog-aws-events & msk)")
final class CatalogOutbox implements OutboxRepository {
    private static final Logger LOG = LoggerFactory.getLogger(CatalogOutbox.class);
    private final JdbcTemplate jdbc;
    private final OutboxPublisher publisher;

    CatalogOutbox(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka, ObjectMapper mapper) {
        this.jdbc = jdbc;
        publisher = new OutboxPublisher(this, event -> publish(kafka, mapper, event), System::nanoTime, result -> { });
    }

    @Scheduled(fixedDelayString = "${bidflow.catalog.outbox.interval-ms:1000}")
    void publishPending() {
        try {
            publisher.publishPending(Instant.now());
        } catch (RuntimeException unavailable) {
            LOG.warn("Catalog Outbox publication incomplete; pending rows will be retried");
        }
    }

    @Override public List<OutboxEvent> findPending() {
        return jdbc.query("""
                select event_id,topic,partition_key,correlation_id,event_type,payload::text,occurred_at
                from catalog_creation_outbox where published_at is null order by occurred_at, event_id limit 25
                """, (row, index) -> new OutboxEvent(row.getObject("event_id", UUID.class), row.getString("topic"),
                row.getString("partition_key"), row.getString("correlation_id"), row.getString("event_type"),
                row.getString("payload"), row.getTimestamp("occurred_at").toInstant(), null));
    }

    @Override public void markPublished(UUID eventId, Instant publishedAt) {
        jdbc.update("update catalog_creation_outbox set published_at=? where event_id=? and published_at is null",
                Timestamp.from(publishedAt), eventId);
    }

    private static void publish(KafkaTemplate<String, String> kafka, ObjectMapper mapper, OutboxEvent event) {
        try {
            JsonNode payload = mapper.readTree(event.payload());
            var envelope = new EventEnvelope<>(event.eventId(), event.eventType(), 1, event.occurredAt(), event.correlationId(), payload);
            kafka.send(event.topic(), event.key(), mapper.writeValueAsString(envelope)).get(6, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Catalog publication interrupted", interrupted);
        } catch (Exception failure) {
            throw new IllegalStateException("Catalog publication failed", failure);
        }
    }
}
