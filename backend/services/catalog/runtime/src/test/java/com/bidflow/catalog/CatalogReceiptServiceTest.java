package com.bidflow.catalog;

import static com.bidflow.catalog.CatalogReceiptService.fingerprint;
import static org.assertj.core.api.Assertions.assertThat;

import com.bidflow.application.listing.ListingRegistrationCommand;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CatalogReceiptServiceTest {
    private static final UUID FIRST = UUID.fromString("cc03da22-6969-444f-8517-628aba18aed9");
    private static final UUID SECOND = UUID.fromString("cc03da22-6969-444f-8517-628aba18aeda");

    @Test void normalizesWhitespaceWithoutAliasingFieldsContainingDelimiters() {
        var original = draft("Camera | A", "A long fixture title", List.of(FIRST, SECOND));
        assertThat(fingerprint(draft(" Camera | A ", " A long fixture title ", List.of(FIRST, SECOND))))
                .isEqualTo(fingerprint(original));
        assertThat(fingerprint(draft("Camera ", " A|A long fixture title", List.of(FIRST, SECOND))))
                .isNotEqualTo(fingerprint(original));
        assertThat(fingerprint(draft("Camera | A", "A long fixture title", List.of(SECOND, FIRST))))
                .isNotEqualTo(fingerprint(original));
    }

    private static ListingRegistrationCommand draft(String title, String description, List<UUID> uploads) {
        return new ListingRegistrationCommand("test-key", title, description, "DIGITAL", "GOOD", 10,
                Instant.parse("2026-11-01T12:00:00Z"), Instant.parse("2026-11-01T12:30:00Z"), uploads);
    }
}
