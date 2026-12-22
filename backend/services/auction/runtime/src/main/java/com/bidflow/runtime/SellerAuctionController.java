package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcSellerAuctions;
import com.bidflow.adapters.persistence.JdbcSellerAuctions.Result;
import com.bidflow.application.auction.PublicAuctionProduct;
import com.bidflow.domain.bid.WonAmount;
import com.bidflow.application.auction.SellerProductEdit;
import com.bidflow.application.storage.ObjectStorage;
import java.util.HashSet;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import software.amazon.awssdk.core.exception.SdkException;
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
    private final ObjectStorage storage;
    private final Optional<CatalogPublicAuctionRoute> catalog;

    SellerAuctionController(JdbcTemplate jdbc, TransactionTemplate transaction, MemberAccounts members,
                            Clock clock, Optional<CatalogPublicAuctionRoute> catalog, ObjectStorage storage) {
        this.auctions = new JdbcSellerAuctions(jdbc, transaction, clock);
        this.members = members;
        this.clock = clock;
        this.catalog = catalog;
        this.storage = storage;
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

    @GetMapping("/product")
    ResponseEntity<?> product(Principal viewer, @PathVariable UUID auctionId) {
        var entry = auctions.find(auctionId, viewer.getName()).orElse(null);
        if (entry == null) return result(Result.NOT_FOUND);
        if (!entry.editableAt(clock.instant())) return result(Result.NOT_EDITABLE);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new ProductDetails(
                entry.auction().version(), productOf(entry).description(), imageIds(entry)));
    }

    @PatchMapping("/product")
    ResponseEntity<?> editProduct(Principal viewer, @PathVariable UUID auctionId, @RequestBody ProductUpdate request) {
        Long version = version(request.version());
        if (version == null) return error(HttpStatus.BAD_REQUEST, "INVALID_AUCTION_VERSION");
        String seller = viewer.getName();
        var entry = auctions.find(auctionId, seller).orElse(null);
        if (entry == null) return result(Result.NOT_FOUND);
        if (!entry.editableAt(clock.instant())) return result(Result.NOT_EDITABLE);
        if (entry.auction().version() != version) return result(Result.VERSION_MISMATCH);
        members.checkTrade(seller);
        var edit = new SellerProductEdit(request.description(), request.images());
        String description = edit.validatedDescription();
        UUID revision = entry.catalogMedia() ? UUID.randomUUID() : null;
        List<JdbcSellerAuctions.Photo> photos = revision == null ? legacyPhotos(entry, seller, edit) : List.of();
        if (revision != null) catalogRequired().stage(auctionId, seller, entry.revision(), revision, edit);
        return result(members.trade(seller, () -> auctions.updateProduct(
                auctionId, seller, version, description, photos, revision, correlationId())));
    }

    @GetMapping("/relist")
    ResponseEntity<?> relist(Principal viewer, @PathVariable UUID auctionId) {
        var entry = auctions.find(auctionId, viewer.getName()).orElse(null);
        if (entry == null) return result(Result.NOT_FOUND);
        if (!entry.unsold()) return error(HttpStatus.CONFLICT, "AUCTION_NOT_UNSOLD");
        var product = productOf(entry);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Relist(entry.title(), product.description(), product.categoryId(), product.conditionGrade(), imageIds(entry)));
    }

    @PostMapping("/relist/images/{imageId}")
    ResponseEntity<?> copyPhoto(Principal viewer, @PathVariable UUID auctionId, @PathVariable UUID imageId) {
        String seller = viewer.getName();
        var entry = auctions.find(auctionId, seller).orElse(null);
        if (entry == null) return result(Result.NOT_FOUND);
        if (!entry.unsold()) return error(HttpStatus.CONFLICT, "AUCTION_NOT_UNSOLD");
        members.checkTrade(seller);
        UUID upload = UUID.randomUUID();
        if (entry.catalogMedia()) {
            catalogRequired().copy(auctionId, seller, entry.revision(), imageId, upload);
        } else {
            var photo = auctions.photos(entry.auction().productId()).stream()
                    .filter(row -> row.id().equals(imageId)).findFirst().orElse(null);
            if (photo == null) return result(Result.NOT_FOUND);
            if (catalog.isPresent()) catalog.get().copyLegacy(auctionId, seller, photo.objectKey(), upload);
            else storage.copyListingImage(photo.objectKey(), SellerProductEdit.key(seller, upload));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new CopiedImage(upload));
    }

    private PublicAuctionProduct productOf(JdbcSellerAuctions.Entry entry) {
        if (!entry.catalogProduct() && entry.revision() == null) return entry.product();
        return catalogRequired().product(entry.auction().auctionId()).orElseThrow(CatalogPublicAuctionRoute.Unavailable::new);
    }

    private List<UUID> imageIds(JdbcSellerAuctions.Entry entry) {
        return entry.catalogMedia() ? catalogRequired().list(entry.auction().auctionId()).orElseThrow(CatalogPublicAuctionRoute.Unavailable::new)
                : auctions.photos(entry.auction().productId()).stream().map(JdbcSellerAuctions.Photo::id).toList();
    }

    private CatalogPublicAuctionRoute catalogRequired() {
        return catalog.orElseThrow(CatalogPublicAuctionRoute.Unavailable::new);
    }

    private List<JdbcSellerAuctions.Photo> legacyPhotos(JdbcSellerAuctions.Entry entry, String seller, SellerProductEdit edit) {
        var existing = auctions.photos(entry.auction().productId());
        var selected = edit.images().stream().map(image -> {
            if (image.imageId() == null) return new JdbcSellerAuctions.Photo(
                    UUID.randomUUID(), SellerProductEdit.uploadKey(seller, image.uploadId(), storage));
            return existing.stream().filter(photo -> photo.id().equals(image.imageId()))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("unknown image"));
        }).toList();
        if (new HashSet<>(selected.stream().map(JdbcSellerAuctions.Photo::objectKey).toList()).size() != selected.size()) {
            throw new IllegalArgumentException("duplicate images");
        }
        return selected;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> invalidProduct() {
        return error(HttpStatus.BAD_REQUEST, "INVALID_PRODUCT_EDIT");
    }

    @ExceptionHandler({CatalogPublicAuctionRoute.Unavailable.class, SdkException.class})
    ResponseEntity<?> productUnavailable() {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "PRODUCT_MEDIA_UNAVAILABLE");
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
    record ProductUpdate(JsonNode version, String description, List<SellerProductEdit.Image> images) {}
    record ProductDetails(long version, String description, List<UUID> imageIds) {}
    record CopiedImage(UUID uploadId) {}
    record Relist(String title, String description, String categoryId, String conditionGrade, List<UUID> imageIds) {}
    record Error(String code) {}
}
