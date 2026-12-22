package com.bidflow.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchStateConsumerTest {
    static final String PRODUCT = "5a814ebc-0147-43a0-8325-8a85893148d0";
    static final String EVENT = "25558096-e818-40c6-8e48-90dbac2cd8b6";
    private final List<Long> writtenVersions = new ArrayList<>();
    private final SearchStateConsumer consumer = new SearchStateConsumer(new ObjectMapper(),
            Clock.fixed(Instant.parse("2026-11-30T01:00:00Z"), ZoneOffset.UTC),
            (id, version, document) -> {
                assertThat(id).isEqualTo(PRODUCT);
                assertThat(document.keySet()).containsExactlyInAnyOrder("productId", "searchVersion", "searchable");
                assertThat(document).containsEntry("productId", id).containsEntry("searchable", false);
                assertThat(((Number) document.get("searchVersion")).longValue()).isEqualTo(version - 1);
                writtenVersions.add(version);
            });

    @Test
    void fixedClockRequiresExplicitRehearsalAndLoopbackBinding() {
        var app = new SearchApplication();
        var env = new MockEnvironment().withProperty("bidflow.search.e2e-clock", "2030-01-01T12:00:00Z")
                .withProperty("server.address", "127.0.0.1");
        assertThat(app.searchConsumerClock(env)).isEqualTo(Clock.systemUTC());
        env.setActiveProfiles("local-split-e2e");
        assertThat(app.searchConsumerClock(env).instant()).isEqualTo(Instant.parse("2030-01-01T12:00:00Z"));
        env.setProperty("server.address", "0.0.0.0");
        assertThatThrownBy(() -> app.searchConsumerClock(env)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void hiddenStateIsWrittenWithAnExternalVersion() {
        consumer.consume(record(PRODUCT, event(4)));
        assertThat(writtenVersions).containsExactly(5L);
    }

    @Test
    void invalidKeyPrivateFieldAndOverflowNeverReachTheIndex() {
        for (var input : List.of(record("bad-key", event(4)), record(PRODUCT, event(Long.MAX_VALUE)),
                record(PRODUCT, event(4).replace("\"searchable\":false", "\"searchable\":false,\"sellerId\":\"private\"")),
                record(PRODUCT, event(4).replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\"")),
                record(PRODUCT, event(4) + "{}"))) {
            assertThatThrownBy(() -> consumer.consume(input))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid search state event");
        }
        assertThat(writtenVersions).isEmpty();
    }

    static ConsumerRecord<String, String> record(String key, String value) {
        return new ConsumerRecord<>("search-state-event", 0, 0, key, value);
    }

    static String event(long version) {
        return """
                {"eventId":"%s","eventType":"SearchListingChanged","schemaVersion":1,
                "occurredAt":"2026-01-01T00:00:00Z","correlationId":"test",
                "payload":{"productId":"%s","searchVersion":%d,"searchable":false}}
                """.formatted(EVENT, PRODUCT, version);
    }

    static String visible(long version) {
        return event(version).replace("\"searchable\":false", """
                "searchable":true,"title":"카메라","categoryId":"DIGITAL","hasThumbnail":true,
                "currentPrice":10,"status":"ACTIVE","auctionId":"be097c54-09d1-45c9-8fff-56e133071b6a",
                "startsAt":"2026-01-01T00:00:00Z","endsAt":"2026-01-02T00:00:00Z"
                """.strip());
    }
}
