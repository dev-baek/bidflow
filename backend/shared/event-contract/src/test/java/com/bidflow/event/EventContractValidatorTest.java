package com.bidflow.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import java.util.HashMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EventContractValidatorTest {

    private static final Instant OCCURRED_AT = Instant.parse("2026-11-12T00:00:00Z");

    @Test
    void acceptsListingPublishedWithDocumentedTopicKeyAndPayload() {
        EventEnvelope<Map<String, Object>> event = envelope(Map.of(
                "productId", "product-1",
                "sellerId", "seller-1",
                "title", "중고 카메라",
                "categoryId", "DIGITAL",
                "publishedAt", "2026-11-12T00:00:00Z",
                "listingVersion", 1));

        assertThat(EventContractValidator.validate("listing-event", "product-1", event)).isEmpty();
    }

    @Test
    void rejectsListingPublishedWithoutARequiredPayloadField() {
        EventEnvelope<Map<String, Object>> event = envelope(Map.of(
                "productId", "product-1",
                "sellerId", "seller-1",
                "title", "중고 카메라",
                "categoryId", "DIGITAL",
                "publishedAt", "2026-11-12T00:00:00Z"));

        assertThat(EventContractValidator.validate("listing-event", "product-1", event))
                .containsExactly(EventContractViolation.requiredPayloadFieldMissing("listingVersion"));
    }

    @Test
    void rejectsAKeyThatDoesNotMatchTheDocumentedProductId() {
        EventEnvelope<Map<String, Object>> event = envelope(Map.of(
                "productId", "product-1",
                "sellerId", "seller-1",
                "title", "중고 카메라",
                "categoryId", "DIGITAL",
                "publishedAt", "2026-11-12T00:00:00Z",
                "listingVersion", 1));

        assertThat(EventContractValidator.validate("listing-event", "seller-1", event))
                .containsExactly(EventContractViolation.partitionKeyMismatch("productId"));
    }

    @Test
    void checksTheSearchKeyVersionRangeAndPublicAllowlist() {
        String product = "11111111-1111-1111-1111-111111111111";
        Map<String, Object> visible = new HashMap<>(Map.ofEntries(
                Map.entry("productId", product), Map.entry("searchVersion", 1), Map.entry("searchable", true),
                Map.entry("auctionId", "22222222-2222-2222-2222-222222222222"), Map.entry("hasThumbnail", true),
                Map.entry("title", "camera"), Map.entry("categoryId", "DIGITAL"), Map.entry("currentPrice", 10),
                Map.entry("status", "ACTIVE"), Map.entry("startsAt", OCCURRED_AT.toString()),
                Map.entry("endsAt", OCCURRED_AT.plusSeconds(600).toString())));
        assertThat(searchViolations(product, 1, visible)).isEmpty();
        assertThat(searchViolations("wrong-key", 1, visible)).containsExactly(EventContractViolation.partitionKeyMismatch("productId"));
        assertThat(searchViolations(product, 2, visible)).isNotEmpty();
        visible.put("currentPrice", 1_000_000_000);
        assertThat(searchViolations(product, 1, visible)).isEmpty();
        for (Object invalid : java.util.List.of(9, 1_000_000_001, 10.0, "10")) {
            visible.put("currentPrice", invalid);
            assertThat(searchViolations(product, 1, visible)).isNotEmpty();
        }
        visible.put("currentPrice", 10);
        for (String privateField : java.util.List.of("bidderId", "sellerId", "winnerMaximum", "thumbnailObjectKey")) {
            visible.put(privateField, "private");
            assertThat(searchViolations(product, 1, visible)).isNotEmpty();
            visible.remove(privateField);
        }
        assertThat(searchViolations(product, 1, Map.of("productId", product, "searchVersion", 2, "searchable", false))).isEmpty();
        assertThat(searchViolations(product, 1, Map.of("productId", product, "searchVersion", 2, "searchable", false, "currentPrice", 10))).isNotEmpty();
    }

    private static java.util.List<EventContractViolation> searchViolations(String key, int schema, Map<String, Object> payload) {
        return EventContractValidator.validate(SearchStateEvent.TOPIC, key,
                new EventEnvelope<>(UUID.randomUUID(), SearchStateEvent.TYPE, schema, OCCURRED_AT, "test", payload));
    }

    @Test
    void exposesEveryContractDefinedForTheInitialTopics() {
        assertThat(EventContracts.all())
                .extracting(contract -> contract.topic() + ":" + contract.eventType() + ":" + contract.partitionKeyField())
                .containsExactlyInAnyOrder(
                        "bid-command:BidCommandRequested:auctionId",
                        "bid-event:BidAccepted:auctionId",
                        "bid-event:BidRejected:auctionId",
                        "bid-event:AuctionExtended:auctionId",
                        "bid-event:AuctionEnded:auctionId",
                        "listing-event:ListingPublished:productId",
                        "listing-event:ListingUpdated:productId",
                        "listing-event:ListingUnpublished:productId",
                        "search-state-event:SearchListingChanged:productId",
                        "auction-creation-command:AuctionCreationRequested:productId",
                        "auction-creation-result:AuctionCreated:productId",
                        "auction-creation-result:AuctionCreationRejected:productId");
    }

    private static EventEnvelope<Map<String, Object>> envelope(Map<String, Object> payload) {
        return new EventEnvelope<>(
                UUID.fromString("b9347c5f-b02f-4a67-89c9-2d2272ed1a32"),
                "ListingPublished",
                1,
                OCCURRED_AT,
                "request-1",
                payload);
    }
}
