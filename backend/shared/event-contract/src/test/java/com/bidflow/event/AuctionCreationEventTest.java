package com.bidflow.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AuctionCreationEventTest {
    private static final String REGISTRATION = "00000000-0000-0000-0000-000000000001";
    private static final String PRODUCT = "00000000-0000-0000-0000-000000000002";
    private static final String AUCTION = "a0000000-0000-0000-0000-000000000003";
    private static final Instant ACCEPTED = Instant.parse("2026-11-01T12:00:00Z");

    @Test void readsV1RequestsAsTypedDataWithExactTopicKey() {
        var event = envelope(AuctionCreationEvent.REQUESTED, 1, payload());
        var request = AuctionCreationEvent.readRequest(PRODUCT, event);
        assertThat(request.auctionId()).isEqualTo(UUID.fromString(AUCTION));
        assertThat(request.startingPrice()).isEqualTo(10);
        assertThat(request.acceptedAt()).isEqualTo(ACCEPTED);
        assertThat(EventContractValidator.validate(AuctionCreationEvent.COMMAND_TOPIC, PRODUCT, event)).isEmpty();
        assertThatThrownBy(() -> AuctionCreationEvent.readRequest(AUCTION, event)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsExtraFieldsWrongTypesVersionsAndInvalidValues() {
        var invalid = Map.of("startingPrice", new Object[]{"10", 10.0, 9, 1_000_000_001L},
                "auctionId", new Object[]{AUCTION.toUpperCase(), "1-0-0-0-3"},
                "acceptedAt", new Object[]{"2026-11-01T21:00:00+09:00"},
                "hasThumbnail", new Object[]{"true"}, "objectKey", new Object[]{"unexpected"});
        invalid.forEach((name, values) -> {
            for (Object value : values) {
                var payload = payload();
                payload.put(name, value);
                var event = envelope(AuctionCreationEvent.REQUESTED, 1, payload);
                assertThatThrownBy(() -> AuctionCreationEvent.readRequest(PRODUCT, event)).isInstanceOf(IllegalArgumentException.class);
                assertThat(EventContractValidator.validate(AuctionCreationEvent.COMMAND_TOPIC, PRODUCT, event)).isNotEmpty();
            }
        });
        assertThatThrownBy(() -> AuctionCreationEvent.readRequest(PRODUCT, envelope(AuctionCreationEvent.REQUESTED, 2, payload())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void resultsDistinguishCreatedFromRejectedAndRejectExtraOrUnstableCodes() {
        var binding = Map.<String, Object>of("registrationId", REGISTRATION, "productId", PRODUCT, "auctionId", AUCTION);
        var created = envelope(AuctionCreationEvent.CREATED, 1, binding);
        assertThat(AuctionCreationEvent.readResult(PRODUCT, created).reasonCode()).isNull();
        assertThat(EventContractValidator.validate(AuctionCreationEvent.RESULT_TOPIC, PRODUCT, created)).isEmpty();
        var rejectedFields = new HashMap<>(binding);
        rejectedFields.put("reasonCode", "START_TIME_PASSED");
        var rejected = envelope(AuctionCreationEvent.REJECTED, 1, rejectedFields);
        assertThat(AuctionCreationEvent.readResult(PRODUCT, rejected).reasonCode()).isEqualTo("START_TIME_PASSED");
        assertThat(EventContractValidator.validate(AuctionCreationEvent.RESULT_TOPIC, PRODUCT, rejected)).isEmpty();
        assertThatThrownBy(() -> AuctionCreationEvent.readResult(PRODUCT, envelope(AuctionCreationEvent.CREATED, 1, rejectedFields)))
                .isInstanceOf(IllegalArgumentException.class);
        rejectedFields.put("reasonCode", "SERVER_ERROR");
        assertThatThrownBy(() -> AuctionCreationEvent.readResult(PRODUCT, rejected)).isInstanceOf(IllegalArgumentException.class);
    }

    private static Map<String, Object> payload() {
        var values = new HashMap<String, Object>();
        values.put("registrationId", REGISTRATION); values.put("productId", PRODUCT); values.put("auctionId", AUCTION);
        values.put("sellerId", "seller"); values.put("title", "Camera"); values.put("categoryId", "DIGITAL");
        values.put("hasThumbnail", true); values.put("startingPrice", 10);
        values.put("startsAt", "2026-11-01T12:10:00Z"); values.put("endsAt", "2026-11-01T12:30:00Z");
        values.put("acceptedAt", ACCEPTED.toString());
        return values;
    }

    private static EventEnvelope<Map<String, Object>> envelope(String type, int schemaVersion, Map<String, Object> fields) {
        return new EventEnvelope<>(UUID.fromString("00000000-0000-0000-0000-000000000004"), type, schemaVersion, ACCEPTED, REGISTRATION, fields);
    }
}
