package com.bidflow.event;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class AuctionCreationEvent {
    public static final String COMMAND_TOPIC = "auction-creation-command";
    public static final String RESULT_TOPIC = "auction-creation-result";
    public static final String REQUESTED = "AuctionCreationRequested";
    public static final String CREATED = "AuctionCreated";
    public static final String REJECTED = "AuctionCreationRejected";
    private static final Set<String> REQUEST_FIELDS = Set.of("registrationId", "productId", "auctionId", "sellerId", "title",
            "categoryId", "hasThumbnail", "startingPrice", "startsAt", "endsAt", "acceptedAt");
    private static final Set<String> CREATED_FIELDS = Set.of("registrationId", "productId", "auctionId");
    private static final Set<String> REJECTED_FIELDS = Set.of("registrationId", "productId", "auctionId", "reasonCode");
    private static final Set<String> REASONS = Set.of("START_TIME_PASSED", "INVALID_SCHEDULE");
    static final EventContract REQUEST_CONTRACT = new EventContract(COMMAND_TOPIC, REQUESTED, "productId", List.copyOf(REQUEST_FIELDS));
    static final EventContract CREATED_CONTRACT = new EventContract(RESULT_TOPIC, CREATED, "productId", List.copyOf(CREATED_FIELDS));
    static final EventContract REJECTED_CONTRACT = new EventContract(RESULT_TOPIC, REJECTED, "productId", List.copyOf(REJECTED_FIELDS));

    private AuctionCreationEvent() { }

    public static Request readRequest(String key, EventEnvelope<Map<String, Object>> event) {
        require(REQUESTED.equals(event.eventType()));
        var payload = fields(event, REQUEST_FIELDS);
        var product = uuid(payload.get("productId"));
        require(product.toString().equals(key));
        Object thumb = payload.get("hasThumbnail");
        require(thumb instanceof Boolean);
        Object amount = payload.get("startingPrice");
        require(amount instanceof Integer || amount instanceof Long);
        long won = ((Number) amount).longValue();
        require(won >= 10 && won <= 1_000_000_000);
        return new Request(uuid(payload.get("registrationId")), product, uuid(payload.get("auctionId")),
                text(payload.get("sellerId"), 1, 128), text(payload.get("title"), 2, 100), text(payload.get("categoryId"), 1, 64),
                (Boolean) thumb, won, instant(payload.get("startsAt")), instant(payload.get("endsAt")), instant(payload.get("acceptedAt")));
    }

    public static Result readResult(String key, EventEnvelope<Map<String, Object>> event) {
        boolean rejected = REJECTED.equals(event.eventType());
        require(rejected || CREATED.equals(event.eventType()));
        var payload = fields(event, rejected ? REJECTED_FIELDS : CREATED_FIELDS);
        var product = uuid(payload.get("productId"));
        require(product.toString().equals(key));
        String reason = rejected ? text(payload.get("reasonCode"), 1, 32) : null;
        if (rejected) require(REASONS.contains(reason));
        return new Result(uuid(payload.get("registrationId")), product, uuid(payload.get("auctionId")), reason);
    }

    static boolean applies(String type) {
        return REQUESTED.equals(type) || CREATED.equals(type) || REJECTED.equals(type);
    }

    static boolean valid(String key, EventEnvelope<Map<String, Object>> event) {
        try {
            if (REQUESTED.equals(event.eventType())) readRequest(key, event);
            else readResult(key, event);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static Map<String, Object> fields(EventEnvelope<Map<String, Object>> event, Set<String> expected) {
        require(event.schemaVersion() == 1 && event.eventId() != null && event.occurredAt() != null);
        text(event.correlationId(), 1, 128);
        var payload = event.payload();
        require(payload != null && payload.keySet().equals(expected));
        return payload;
    }

    private static String text(Object value, int min, int max) {
        if (!(value instanceof String text) || text.isBlank() || text.trim().length() < min || text.length() > max) throw invalid();
        return text;
    }

    private static UUID uuid(Object value) {
        String text = text(value, 36, 36);
        UUID id;
        try { id = UUID.fromString(text); }
        catch (IllegalArgumentException malformed) { throw invalid(); }
        require(id.toString().equals(text));
        return id;
    }

    private static Instant instant(Object value) {
        String text = text(value, 20, 35);
        require(text.endsWith("Z"));
        try { return Instant.parse(text); }
        catch (DateTimeParseException invalidTime) { throw invalid(); }
    }

    private static void require(boolean valid) { if (!valid) throw invalid(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("invalid auction creation event"); }

    public record Request(UUID registrationId, UUID productId, UUID auctionId, String sellerId, String title, String categoryId,
                          boolean hasThumbnail, long startingPrice, Instant startsAt, Instant endsAt, Instant acceptedAt) { }
    public record Result(UUID registrationId, UUID productId, UUID auctionId, String reasonCode) { }
}
