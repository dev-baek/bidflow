package com.bidflow.adapters.events;

import com.bidflow.event.AuctionCreationEvent;
import com.bidflow.event.EventEnvelope;
import com.bidflow.event.EventEnvelopeValidator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class AuctionCreationMessageReader {
    private static final TypeReference<Map<String, Object>> PAYLOAD = new TypeReference<>() { };
    private static final Set<String> TYPES = Set.of(AuctionCreationEvent.REQUESTED, AuctionCreationEvent.CREATED, AuctionCreationEvent.REJECTED);
    private final ObjectMapper mapper;
    private final ObjectReader reader;

    public AuctionCreationMessageReader(ObjectMapper mapper) {
        this.mapper = mapper;
        reader = mapper.readerFor(JsonNode.class).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public EventEnvelope<Map<String, Object>> read(String raw, Instant now) {
        try {
            JsonNode root = reader.readValue(raw);
            if (!root.isObject() || root.size() != 6 || !root.path("payload").isObject()
                    || !root.path("schemaVersion").isInt()) throw invalid();
            var idText = text(root, "eventId");
            var timeText = text(root, "occurredAt");
            var id = UUID.fromString(idText);
            if (!id.toString().equals(idText) || !timeText.endsWith("Z")) throw invalid();
            var event = new EventEnvelope<>(id, text(root, "eventType"), root.path("schemaVersion").intValue(),
                    Instant.parse(timeText), text(root, "correlationId"), mapper.convertValue(root.path("payload"), PAYLOAD));
            if (!EventEnvelopeValidator.validate(event, now, Duration.ofMinutes(1), TYPES).isEmpty()) throw invalid();
            return event;
        } catch (Exception ignored) {
            throw invalid();
        }
    }

    private static String text(JsonNode root, String key) {
        String value = root.path(key).textValue();
        if (value == null) throw invalid();
        return value;
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("invalid auction creation envelope"); }
}
