package com.bidflow.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bidflow.application.auction.AuctionDetailSnapshot;
import com.bidflow.application.auction.PublicAuctionProduct;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class AuctionDetailControllerTest {
    private static final UUID AUCTION_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final Instant START = Instant.parse("2030-01-01T11:30:00Z");
    private static final Instant END = Instant.parse("2030-01-01T12:00:00Z");
    private static final PublicAuctionProduct PRODUCT = new PublicAuctionProduct("DIGITAL", "GOOD", "테스트 상품 설명");

    @Test
    void usesTheServerPriceRuleOnlyDuringTheBiddingWindow() {
        var active = snapshot(21_000, "SCHEDULED", PRODUCT, false);
        var opened = response(active, START, Optional.empty());
        assertThat(opened.startingPrice()).isEqualTo(10_000);
        assertThat(opened.acceptedBidCount()).isEqualTo(2);
        assertThat(opened.minimumBid()).isEqualTo(22_000L);
        assertThat(opened.product()).isEqualTo(PRODUCT);
        assertThat(response(active, START.minusMillis(1), Optional.empty()).minimumBid()).isNull();
        assertThat(response(active, END, Optional.empty()).minimumBid()).isNull();
        assertThat(response(snapshot(1_000_000_000, "ACTIVE", PRODUCT, false), START, Optional.empty()).minimumBid()).isNull();
        assertThat(response(snapshot(1_000_000_001, "ENDED", PRODUCT, false), END, Optional.empty()).minimumBid()).isNull();
        assertThat(response(snapshot(21_000, "CANCELLED", null, false), START, Optional.empty()).minimumBid()).isNull();
    }

    @Test
    void keepsPriceAvailableIfCatalogProductCannotBeRead() {
        var route = mock(CatalogPublicAuctionRoute.class);
        var fallback = new PublicAuctionProduct("DIGITAL", null, null);
        var split = snapshot(21_000, "ACTIVE", fallback, true);
        when(route.product(AUCTION_ID)).thenReturn(Optional.of(PRODUCT)).thenThrow(new CatalogPublicAuctionRoute.Unavailable());

        assertThat(response(split, START, Optional.of(route)).product()).isEqualTo(PRODUCT);
        var degraded = response(split, START, Optional.of(route));
        assertThat(degraded.product()).isEqualTo(fallback);
        assertThat(degraded.minimumBid()).isEqualTo(22_000L);
    }

    @Test
    void returnsNotFoundWhenSnapshotDoesNotExist() {
        var response = new AuctionDetailController(id -> Optional.empty(), Clock.fixed(START, ZoneOffset.UTC), Optional.empty())
                .get(AUCTION_ID);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).isEqualTo(new AuctionDetailController.Error("AUCTION_NOT_FOUND"));
    }

    private static AuctionDetailController.Response response(AuctionDetailSnapshot snapshot, Instant now,
                                                               Optional<CatalogPublicAuctionRoute> catalog) {
        var result = new AuctionDetailController(id -> Optional.of(snapshot), Clock.fixed(now, ZoneOffset.UTC), catalog)
                .get(AUCTION_ID);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (AuctionDetailController.Response) result.getBody();
    }

    private static AuctionDetailSnapshot snapshot(long price, String state, PublicAuctionProduct product, boolean catalog) {
        return new AuctionDetailSnapshot(AUCTION_ID, "camera", true, price, START, END, state, 7,
                null, null, 10_000, 2, product, catalog);
    }
}
