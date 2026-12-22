package com.bidflow.search;

import com.bidflow.event.EventContractValidator;
import com.bidflow.event.EventEnvelope;
import com.bidflow.event.EventEnvelopeValidator;
import com.bidflow.event.SearchStateEvent;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class SearchStateConsumer {
    static final String LISTENER = "search-state";
    private static final Logger log = LoggerFactory.getLogger(SearchStateConsumer.class);
    private static final TypeReference<Map<String, Object>> PAYLOAD = new TypeReference<>() {};
    private final ObjectMapper mapper;
    private final ObjectReader envelopeReader;
    private final Clock clock;
    private final IndexWriter writer;

    SearchStateConsumer(ObjectMapper mapper, Clock clock, IndexWriter writer) {
        this.mapper = mapper;
        this.envelopeReader = mapper.readerFor(JsonNode.class)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.clock = clock;
        this.writer = writer;
    }

    @KafkaListener(id = LISTENER, idIsGroup = false, topics = SearchStateEvent.TOPIC)
    void consume(ConsumerRecord<String, String> record) {
        EventEnvelope<Map<String, Object>> event = null;
        try {
            event = decode(record.value());
            if (!EventEnvelopeValidator.validate(event, clock.instant(), Duration.ofMinutes(1), Set.of(SearchStateEvent.TYPE)).isEmpty()
                    || !EventContractValidator.validate(record.topic(), record.key(), event).isEmpty()
                    || ((Number) event.payload().get("searchVersion")).longValue() == Long.MAX_VALUE) {
                throw new IllegalArgumentException();
            }
        } catch (Exception ignored) {
            log.warn("Invalid search event topic={} partition={} offset={} eventId={}",
                    record.topic(), record.partition(), record.offset(), event == null ? null : event.eventId());
            throw new IllegalArgumentException("invalid search state event");
        }

        try {
            long version = ((Number) event.payload().get("searchVersion")).longValue();
            writer.write(record.key(), version + 1, event.payload());
        } catch (RuntimeException failure) {
            log.warn("Search index write failed topic={} partition={} offset={} eventId={}",
                    record.topic(), record.partition(), record.offset(), event.eventId());
            throw failure;
        }
    }

    private EventEnvelope<Map<String, Object>> decode(String value) throws Exception {
        JsonNode root = envelopeReader.readValue(value);
        JsonNode schema = root.required("schemaVersion");
        if (!schema.isIntegralNumber() || !schema.canConvertToInt()) throw new IllegalArgumentException();
        String id = requiredText(root, "eventId");
        UUID eventId = UUID.fromString(id);
        if (!eventId.toString().equals(id)) throw new IllegalArgumentException();
        return new EventEnvelope<>(eventId, requiredText(root, "eventType"), schema.intValue(),
                Instant.parse(requiredText(root, "occurredAt")), requiredText(root, "correlationId"),
                mapper.convertValue(root.required("payload"), PAYLOAD));
    }

    private static String requiredText(JsonNode root, String field) {
        JsonNode node = root.required(field);
        if (!node.isTextual()) throw new IllegalArgumentException();
        return node.textValue();
    }

    @FunctionalInterface
    interface IndexWriter {
        void write(String id, long externalVersion, Map<String, Object> document);
    }
}
