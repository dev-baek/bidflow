package com.bidflow.adapters.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class AuctionCreationMessageReaderTest {
    private static final Instant NOW = Instant.parse("2026-11-01T12:00:00Z");
    private static final String MESSAGE = """
            {"eventId":"00000000-0000-0000-0000-000000000001","schemaVersion":1,
            "eventType":"AuctionCreated","occurredAt":"2026-11-01T12:00:00Z","correlationId":"sample","payload":{}}
            """;

    @Test void rejectsNonCanonicalEnvelopeWithoutPuttingRecordContentsInTheError() {
        var reader = new AuctionCreationMessageReader(new ObjectMapper());
        assertThat(reader.read(MESSAGE, NOW).occurredAt()).isEqualTo(NOW);
        for (String raw : List.of(MESSAGE + "{}", MESSAGE.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""),
                MESSAGE.replace("\"payload\":{}", "\"payload\":{\"field\":1,\"field\":2}"),
                MESSAGE.replace("12:00:00Z", "12:01:01Z"), "[{}]")) {
            assertThatThrownBy(() -> reader.read(raw, NOW)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("invalid auction creation envelope").hasNoCause();
        }
    }
}
