package com.bidflow.runtime;

import com.bidflow.application.auction.AuctionDetailSnapshot;
import com.bidflow.application.auction.AuctionDetailSnapshotReader;
import com.bidflow.application.auction.PublicAuctionProduct;
import com.bidflow.domain.bid.BidPriceRules;
import com.bidflow.domain.bid.WonAmount;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auctions")
class AuctionDetailController {
    private final AuctionDetailSnapshotReader snapshots;
    private final Clock clock;
    private final Optional<CatalogPublicAuctionRoute> catalog;

    AuctionDetailController(AuctionDetailSnapshotReader snapshots, Clock clock, Optional<CatalogPublicAuctionRoute> catalog) {
        this.snapshots = snapshots;
        this.clock = clock;
        this.catalog = catalog;
    }

    @GetMapping("/{auctionId}")
    ResponseEntity<?> get(@PathVariable UUID auctionId) {
        return snapshots.findByAuctionId(auctionId)
                .<ResponseEntity<?>>map(snapshot -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response(snapshot)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).body(new Error("AUCTION_NOT_FOUND")));
    }

    private Response response(AuctionDetailSnapshot snapshot) {
        PublicAuctionProduct product = snapshot.product();
        if (snapshot.catalogProduct()) {
            try {
                product = catalog.flatMap(route -> route.product(snapshot.auctionId())).orElse(product);
            } catch (CatalogPublicAuctionRoute.Unavailable unavailable) {
                // Keep the auction's price and timing available while Catalog recovers.
            }
        }
        Instant now = clock.instant();
        return new Response(snapshot.auctionId(), snapshot.title(), snapshot.hasThumbnail(), snapshot.currentPrice(),
                snapshot.startsAt(), snapshot.endsAt(), snapshot.status(), snapshot.auctionVersion(), snapshot.outcome(),
                snapshot.finalPrice(), now, snapshot.startingPrice(), snapshot.acceptedBidCount(), minimumBid(snapshot, now), product);
    }

    private static Long minimumBid(AuctionDetailSnapshot snapshot, Instant now) {
        if (!("SCHEDULED".equals(snapshot.status()) || "ACTIVE".equals(snapshot.status()))
                || now.isBefore(snapshot.startsAt()) || !now.isBefore(snapshot.endsAt())
                || snapshot.currentPrice() < WonAmount.MIN || snapshot.currentPrice() > WonAmount.MAX) return null;
        long minimum = BidPriceRules.minimumNextPrice(snapshot.currentPrice());
        return minimum <= WonAmount.MAX ? minimum : null;
    }

    record Response(UUID auctionId, String title, boolean hasThumbnail, long currentPrice, Instant startsAt, Instant endsAt,
                    String status, long auctionVersion, String outcome, Long finalPrice, Instant serverTime,
                    long startingPrice, long acceptedBidCount, Long minimumBid, PublicAuctionProduct product) {}
    record Error(String code) {}
}
