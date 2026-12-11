package com.bidflow.searchquery.opensearch;

import com.bidflow.searchquery.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

public final class OpenSearchProductSearchReader implements ProductSearchReader {
    private static final String LEGACY_ALIAS = "bidflow-products-read";
    private final OpenSearchTransport transport;
    private final ObjectMapper mapper;
    private final String readAlias;
    private final String thumbnailField;
    private final Clock clock;

    public OpenSearchProductSearchReader(OpenSearchTransport transport, ObjectMapper mapper) {
        this(transport, mapper, Clock.systemUTC());
    }

    public OpenSearchProductSearchReader(OpenSearchTransport transport, ObjectMapper mapper, Clock clock) {
        this(transport, mapper, LEGACY_ALIAS, "thumbnailObjectKey", clock);
    }

    public static OpenSearchProductSearchReader forProjection(OpenSearchTransport transport, ObjectMapper mapper, String readAlias) {
        return forProjection(transport, mapper, readAlias, Clock.systemUTC());
    }

    public static OpenSearchProductSearchReader forProjection(OpenSearchTransport transport, ObjectMapper mapper, String readAlias, Clock clock) {
        return new OpenSearchProductSearchReader(transport, mapper, readAlias, "hasThumbnail", clock);
    }

    private OpenSearchProductSearchReader(OpenSearchTransport transport, ObjectMapper mapper, String readAlias, String thumbnailField, Clock clock) {
        this.transport = transport;
        this.mapper = mapper;
        this.readAlias = readAlias;
        this.thumbnailField = thumbnailField;
        this.clock = clock;
    }
    @Override public SearchListingsPage search(SearchListingsQuery query) {
        try {
            var now = clock.instant();
            var response = transport.execute("POST", "/" + readAlias + "/_search", mapper.writeValueAsString(body(query, now)));
            if (!response.successful()) throw new SearchUnavailableException("OpenSearch status " + response.status());
            return page(query, mapper.readTree(response.body()), now);
        } catch (SearchUnavailableException | InvalidSearchQueryException exception) { throw exception;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new SearchUnavailableException("OpenSearch request interrupted.");
        } catch (Exception exception) {
            throw new SearchUnavailableException("OpenSearch search failed.");
        }
    }
    private Map<String, Object> body(SearchListingsQuery query, Instant now) {
        List<Map<String, Object>> filters = new ArrayList<>();
        filters.add(Map.of("term", Map.of("searchable", true)));
        query.categoryId().ifPresent(value -> filters.add(Map.of("term", Map.of("categoryId", value))));
        query.status().ifPresent(value -> filters.add(statusFilter(value, now)));
        range(query.minPrice(), query.maxPrice()).ifPresent(value -> filters.add(Map.of("range", Map.of("currentPrice", value))));
        query.endsBefore().ifPresent(value -> filters.add(Map.of("range", Map.of("endsAt", Map.of("lte", value.toString())))));
        Map<String, Object> bool = new LinkedHashMap<>(); bool.put("filter", filters);
        if (!query.keyword().trim().isEmpty()) bool.put("must", List.of(Map.of("match", Map.of("title", query.keyword().trim()))));
        Map<String, Object> body = new LinkedHashMap<>(); body.put("query", Map.of("bool", bool)); body.put("size", query.size()); body.put("sort", sort(query.sort()));
        body.put("_source", List.of("productId", "auctionId", "title", "categoryId", thumbnailField, "currentPrice", "status", "startsAt", "endsAt"));
        query.cursor().ifPresent(cursor -> body.put("search_after", decodeCursor(query, cursor)));
        return body;
    }
    private static Map<String, Object> statusFilter(String status, Instant now) {
        var scheduled = Map.of("term", Map.of("status", "SCHEDULED"));
        var reachedStart = Map.of("range", Map.of("startsAt", Map.of("lte", now.toString())));
        if ("SCHEDULED".equals(status)) {
            return Map.of("bool", Map.of("filter", List.of(scheduled), "must_not", List.of(reachedStart)));
        }
        Map<String, Object> stored = Map.of("term", Map.of("status", status));
        if (!"ACTIVE".equals(status)) return stored;
        var scheduledNowOpen = Map.of("bool", Map.of("filter", List.of(scheduled, reachedStart)));
        return Map.of("bool", Map.of("should", List.of(stored, scheduledNowOpen), "minimum_should_match", 1));
    }

    private static String effectiveStatus(JsonNode source, Instant now) {
        var status = source.path("status").asText();
        var startsAt = source.path("startsAt");
        return "SCHEDULED".equals(status) && startsAt.isTextual() && !Instant.parse(startsAt.asText()).isAfter(now) ? "ACTIVE" : status;
    }

    private SearchListingsPage page(SearchListingsQuery query, JsonNode root, Instant now) {
        List<SearchListingItem> items = new ArrayList<>(); JsonNode hits = root.path("hits").path("hits"); List<String> lastSort = List.of();
        for (JsonNode hit : hits) {
            JsonNode source = hit.path("_source");
            String auctionId = source.path("auctionId").asText(null);
            items.add(new SearchListingItem(UUID.fromString(source.path("productId").asText()),
                    auctionId == null ? null : UUID.fromString(auctionId), source.path("title").asText(),
                    source.path("categoryId").asText(), hasThumbnail(source.path(thumbnailField)),
                    source.path("currentPrice").asLong(), effectiveStatus(source, now),
                    Instant.parse(source.path("endsAt").asText())));
            lastSort = values(hit.path("sort"));
        }
        return new SearchListingsPage(items, items.size() == query.size() ? Optional.of(encodeCursor(query, lastSort)) : Optional.empty());
    }
    private boolean hasThumbnail(JsonNode value) {
        return "hasThumbnail".equals(thumbnailField)
                ? value.booleanValue() : value.isTextual() && !value.textValue().isBlank();
    }
    private static Optional<Map<String, Object>> range(Optional<Long> min, Optional<Long> max) { if (min.isEmpty() && max.isEmpty()) return Optional.empty(); Map<String, Object> value = new LinkedHashMap<>(); min.ifPresent(v -> value.put("gte", v)); max.ifPresent(v -> value.put("lte", v)); return Optional.of(value); }
    private static List<Map<String, Object>> sort(SearchSort sort) { String field = switch (sort) { case RELEVANCE -> "_score"; case ENDING_SOON -> "endsAt"; case PRICE_ASC, PRICE_DESC -> "currentPrice"; case NEWEST -> "startsAt"; }; String order = switch (sort) { case PRICE_DESC, NEWEST, RELEVANCE -> "desc"; default -> "asc"; }; return List.of(Map.of(field, Map.of("order", order)), Map.of("productId", Map.of("order", "asc"))); }
    private static List<String> values(JsonNode node) { List<String> values = new ArrayList<>(); node.forEach(value -> values.add(value.asText())); return values; }
    private String encodeCursor(SearchListingsQuery query, List<String> values) {
        String payload = fingerprint(query) + "\n" + String.join("\n", values);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    private List<Object> decodeCursor(SearchListingsQuery query, String cursor) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\n", -1);
            if (parts.length != 3 || !parts[0].equals(fingerprint(query))) throw new IllegalArgumentException();
            Object first = switch (query.sort()) {
                case PRICE_ASC, PRICE_DESC -> Long.parseLong(parts[1]);
                case RELEVANCE -> Double.parseDouble(parts[1]);
                case ENDING_SOON, NEWEST -> parts[1];
            };
            return List.of(first, parts[2]);
        } catch (IllegalArgumentException exception) {
            throw new InvalidSearchQueryException("invalid cursor");
        }
    }

    private String fingerprint(SearchListingsQuery q) {
        // Keep already-issued Auction cursors valid; projection aliases identify separate generations.
        String scope = LEGACY_ALIAS.equals(readAlias) ? "" : readAlias + "\n";
        String raw = scope + q.keyword().trim() + "|" + q.categoryId().orElse("") + "|" + q.status().orElse("")
                + "|" + q.minPrice().map(Object::toString).orElse("") + "|" + q.maxPrice().map(Object::toString).orElse("")
                + "|" + q.endsBefore().map(Object::toString).orElse("") + "|" + q.sort();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
