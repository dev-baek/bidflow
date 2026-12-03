package com.bidflow.application.auction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bidflow.domain.listing.AuctionDraft;
import com.bidflow.domain.listing.AuctionStatus;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AuctionCreationDeciderTest {
    private static final Instant ACCEPTED = Instant.parse("2026-11-01T12:00:00Z");
    private static final UUID REGISTRATION = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID PRODUCT = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID AUCTION = UUID.fromString("00000000-0000-0000-0000-000000000003");

    @Test void validatesMinimumLeadTimeAtAcceptanceNotAtConsumerArrival() {
        var request = request(600, "Camera");
        var outcome = AuctionCreationDecider.decide(request, ACCEPTED.plusSeconds(599), Optional.empty());
        assertThat(outcome).isInstanceOfSatisfying(AuctionCreationDecider.Created.class, created -> {
            assertThat(created.auction().auctionId()).isEqualTo(AUCTION);
            assertThat(created.auction().status()).isEqualTo(AuctionStatus.SCHEDULED);
            assertThat(created.auction().currentPrice()).isEqualTo(10);
        });
        assertThat(AuctionCreationDecider.decide(request(599, "Camera"), ACCEPTED, Optional.empty()))
                .isEqualTo(new AuctionCreationDecider.Rejected(request(599, "Camera"), AuctionCreationDecider.Reason.INVALID_SCHEDULE));
    }

    @Test void firstArrivalAtStartIsRejectedButExistingDecisionsAreStable() {
        var request = request(600, "Camera");
        var created = AuctionCreationDecider.decide(request, ACCEPTED.plusSeconds(599), Optional.empty());
        var tooLate = AuctionCreationDecider.decide(request, ACCEPTED.plusSeconds(600), Optional.empty());
        assertThat(tooLate).isEqualTo(new AuctionCreationDecider.Rejected(request, AuctionCreationDecider.Reason.START_TIME_PASSED));
        assertThat(AuctionCreationDecider.decide(request, ACCEPTED.plusSeconds(1000), Optional.of(created))).isSameAs(created);
        assertThat(AuctionCreationDecider.decide(request, ACCEPTED, Optional.of(tooLate))).isSameAs(tooLate);
    }

    @Test void refusesToReplaceAnExistingDecisionWithAnotherPayload() {
        var stored = AuctionCreationDecider.decide(request(600, "Camera"), ACCEPTED, Optional.empty());
        assertThatThrownBy(() -> AuctionCreationDecider.decide(request(600, "Different camera"), ACCEPTED, Optional.of(stored)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("conflicting auction creation request");
    }

    @Test void refusesAFirstAcceptanceTimestampBeyondTheClockSkewBudget() {
        var request = request(600, "Camera");
        assertThat(AuctionCreationDecider.decide(request, ACCEPTED.minusSeconds(60), Optional.empty()))
                .isInstanceOf(AuctionCreationDecider.Created.class);
        assertThatThrownBy(() -> AuctionCreationDecider.decide(request, ACCEPTED.minusSeconds(61), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid auction acceptance time");
    }

    private static AuctionCreationDecider.Request request(long leadSeconds, String title) {
        var draft = new AuctionDraft(AUCTION, PRODUCT, "seller", 10, ACCEPTED.plusSeconds(leadSeconds), ACCEPTED.plusSeconds(1300));
        return new AuctionCreationDecider.Request(REGISTRATION, draft, title, "DIGITAL", true, ACCEPTED);
    }
}
