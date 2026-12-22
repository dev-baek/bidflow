package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcSellerAuctions;
import com.bidflow.adapters.persistence.JdbcSellerAuctions.Result;
import com.bidflow.application.auction.PublicAuctionProduct;
import com.bidflow.domain.bid.WonAmount;
import com.bidflow.domain.listing.AuctionStatus;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me/sales/{auctionId}")
class SellerAuctionController {
    private final JdbcSellerAuctions auctions;
    private final MemberAccounts members;
    private final Clock clock;
    private final Optional<CatalogPublicAuctionRoute> catalog;

    SellerAuctionController(JdbcTemplate jdbc, TransactionTemplate transaction, MemberAccounts members,
                            Clock clock, Optional<CatalogPublicAuctionRoute> catalog) {
        this.auctions = new JdbcSellerAuctions(jdbc, transaction, clock);
        this.members = members;
        this.clock = clock;
        this.catalog = catalog;
    }

    @GetMapping
    ResponseEntity<?> get(Principal viewer, @PathVariable UUID auctionId) {
        var entry = auctions.find(auctionId, viewer.getName()).orElse(null);
        if (entry == null) return result(Result.NOT_FOUND);
        var auction = entry.auction();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Details(entry.title(),
                auction.startingPrice(), auction.startsAt(), auction.endsAt(), auction.version(), entry.editableAt(clock.instant())));
    }

    @PatchMapping
    ResponseEntity<?> update(Principal viewer, @PathVariable UUID auctionId, @RequestBody Update request) {
        Long version = version(request.version());
        if (version == null) return error(HttpStatus.BAD_REQUEST, "INVALID_AUCTION_VERSION");
        long price;
        try {
            price = WonAmountJson.read(request.startingPrice());
        } catch (WonAmount.Invalid invalid) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_WON_AMOUNT");
        }
        if (!validTimestamp(request.startsAt()) || !validTimestamp(request.endsAt())) return result(Result.INVALID_TERMS);
        var terms = new JdbcSellerAuctions.Terms(price, request.startsAt(), request.endsAt());
        return result(members.trade(viewer.getName(), () -> auctions.update(auctionId, viewer.getName(), version, terms, correlationId())));
    }

    @PatchMapping("/cancel")
    ResponseEntity<?> cancel(Principal viewer, @PathVariable UUID auctionId, @RequestBody Cancel request) {
        Long version = version(request.version());
        if (version == null) return error(HttpStatus.BAD_REQUEST, "INVALID_AUCTION_VERSION");
        return result(members.trade(viewer.getName(), () -> auctions.cancel(auctionId, viewer.getName(), version, correlationId())));
    }

    @GetMapping("/relist")
    ResponseEntity<?> relist(Principal viewer, @PathVariable UUID auctionId) {
        var entry = auctions.find(auctionId, viewer.getName()).orElse(null);
        if (entry == null) return result(Result.NOT_FOUND);
        if (entry.auction().status() != AuctionStatus.ENDED || !"UNSOLD".equals(entry.outcome())) {
            return error(HttpStatus.CONFLICT, "AUCTION_NOT_UNSOLD");
        }

        PublicAuctionProduct product = entry.product();
        if (entry.catalogProduct()) {
            try {
                product = catalog.flatMap(route -> route.product(auctionId)).orElse(null);
            } catch (CatalogPublicAuctionRoute.Unavailable unavailable) {
                product = null;
            }
            if (product == null) return error(HttpStatus.SERVICE_UNAVAILABLE, "RELIST_PRODUCT_UNAVAILABLE");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Relist(entry.title(), product.description(), product.categoryId(), product.conditionGrade()));
    }

    private static boolean validTimestamp(Instant instant) {
        return instant != null && instant.getEpochSecond() >= 0 && instant.getEpochSecond() < 253402300800L;
    }

    private static Long version(JsonNode version) {
        return version != null && version.isIntegralNumber() && version.canConvertToLong() && version.longValue() > 0
                ? version.longValue() : null;
    }

    private static String correlationId() {
        return Optional.ofNullable(MDC.get("correlationId")).orElseGet(() -> UUID.randomUUID().toString());
    }

    private static ResponseEntity<?> result(Result result) {
        return switch (result) {
            case OK -> ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "AUCTION_NOT_FOUND");
            case NOT_EDITABLE -> error(HttpStatus.CONFLICT, "AUCTION_NOT_EDITABLE");
            case VERSION_MISMATCH -> error(HttpStatus.CONFLICT, "AUCTION_VERSION_MISMATCH");
            case INVALID_TERMS -> error(HttpStatus.BAD_REQUEST, "INVALID_AUCTION_TERMS");
        };
    }

    private static ResponseEntity<Error> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(new Error(code));
    }

    record Update(JsonNode version, JsonNode startingPrice, Instant startsAt, Instant endsAt) {}
    record Cancel(JsonNode version) {}
    record Details(String title, long startingPrice, Instant startsAt, Instant endsAt, long version, boolean editable) {}
    record Relist(String title, String description, String categoryId, String conditionGrade) {}
    record Error(String code) {}
}
