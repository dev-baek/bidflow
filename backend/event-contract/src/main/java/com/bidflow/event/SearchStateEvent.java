package com.bidflow.event;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class SearchStateEvent {
    public static final String TOPIC = "search-state-event";
    public static final String TYPE = "SearchListingChanged";
    private static final Set<String> HIDDEN = Set.of("productId", "searchVersion", "searchable");
    private static final Set<String> VISIBLE = Set.of("productId", "searchVersion", "searchable", "auctionId",
            "title", "categoryId", "hasThumbnail", "currentPrice", "status", "startsAt", "endsAt");

    private SearchStateEvent() {}

    static boolean valid(EventEnvelope<Map<String, Object>> event) {
        var payload = event.payload();
        if (event.schemaVersion() != 1 || payload == null || !(payload.get("searchable") instanceof Boolean visible)
                || !payload.keySet().equals(visible ? VISIBLE : HIDDEN)
                || !uuid(payload.get("productId")) || !integerInRange(payload.get("searchVersion"), 1, Long.MAX_VALUE)) {
            return false;
        }
        return !visible || (uuid(payload.get("auctionId"))
                && nonBlank(payload.get("title")) && nonBlank(payload.get("categoryId"))
                && payload.get("hasThumbnail") instanceof Boolean
                && integerInRange(payload.get("currentPrice"), 10, 1_000_000_000)
                && ("SCHEDULED".equals(payload.get("status")) || "ACTIVE".equals(payload.get("status")))
                && utcInstant(payload.get("startsAt")) && utcInstant(payload.get("endsAt")));
    }

    private static boolean nonBlank(Object value) {
        return value instanceof String text && !text.isBlank();
    }

    private static boolean uuid(Object value) {
        if (!(value instanceof String text)) return false;
        try { return UUID.fromString(text).toString().equals(text); }
        catch (IllegalArgumentException ignored) { return false; }
    }

    private static boolean integerInRange(Object value, long min, long max) {
        return (value instanceof Integer || value instanceof Long)
                && ((Number) value).longValue() >= min && ((Number) value).longValue() <= max;
    }

    private static boolean utcInstant(Object value) {
        if (!(value instanceof String text) || !text.endsWith("Z")) return false;
        try { Instant.parse(text); return true; }
        catch (DateTimeParseException ignored) { return false; }
    }
}
