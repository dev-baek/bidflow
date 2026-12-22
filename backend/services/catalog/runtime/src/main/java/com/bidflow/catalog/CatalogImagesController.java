package com.bidflow.catalog;

import com.bidflow.application.auction.PublicAuctionProduct;
import com.bidflow.application.auction.SellerProductEdit;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import com.bidflow.application.listing.ListingRegistrationUnavailableException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/auctions/{auctionId}")
class CatalogImagesController {
    private final JdbcCatalogImages images;
    private final Optional<CatalogCutoverGuard> guard;
    private final Optional<CatalogCutoverGuard> writes;

    CatalogImagesController(JdbcCatalogImages images, Optional<CatalogCutoverGuard> guard) {
        this.images = images;
        this.writes = guard;
        this.guard = guard.filter(CatalogCutoverGuard::aws);
    }

    @GetMapping("/images")
    ResponseEntity<ImageList> list(@PathVariable UUID auctionId, @RequestParam(required = false) UUID revision, HttpServletRequest request) {
        requireCaller(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new ImageList(images.imageIds(auctionId, revision)));
    }

    @GetMapping("/images/{imageId}")
    ResponseEntity<SignedImage> image(@PathVariable UUID auctionId, @PathVariable UUID imageId, @RequestParam(required = false) UUID revision, HttpServletRequest request) {
        requireCaller(request);
        return images.signedUrl(auctionId, imageId, revision).map(this::signed)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/images/thumbnail")
    ResponseEntity<SignedImage> thumbnail(@PathVariable UUID auctionId, @RequestParam(required = false) UUID revision, HttpServletRequest request) {
        requireCaller(request);
        return images.thumbnail(auctionId, revision).map(this::signed)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/product")
    ResponseEntity<ProductDetails> product(@PathVariable UUID auctionId, @RequestParam(required = false) UUID revision, HttpServletRequest request) {
        requireCaller(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new ProductDetails(images.product(auctionId, revision)));
    }

    @PostMapping("/product-revisions")
    ResponseEntity<Void> stage(@PathVariable UUID auctionId, @RequestBody Stage input, HttpServletRequest request) {
        requireWriteCaller(request);
        images.stage(auctionId, input.previous(), input.revision(), input.seller(), input.edit());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/image-copies")
    ResponseEntity<Void> copy(@PathVariable UUID auctionId, @RequestBody Copy input, HttpServletRequest request) {
        requireWriteCaller(request);
        if (input.legacySource() == null) {
            images.copy(auctionId, input.revision(), input.seller(), input.imageId(), input.uploadId());
        } else {
            images.copyLegacy(input.seller(), input.legacySource(), input.uploadId());
        }
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private void requireWriteCaller(HttpServletRequest request) {
        writes.ifPresent(gate -> gate.require(request, false));
        if (writes.isEmpty() && !"127.0.0.1".equals(request.getRemoteAddr())) {
            throw new ListingRegistrationUnavailableException(null);
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Void> invalid() {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
    }

    record Stage(String seller, UUID previous, UUID revision, SellerProductEdit edit) {}
    record Copy(String seller, UUID revision, UUID imageId, UUID uploadId, String legacySource) {}

    private void requireCaller(HttpServletRequest request) {
        guard.ifPresent(gate -> gate.require(request, false));
    }

    @ExceptionHandler(ListingRegistrationUnavailableException.class)
    ResponseEntity<Void> callerUnavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore()).build();
    }

    @ExceptionHandler(JdbcCatalogImages.Unavailable.class)
    ResponseEntity<Void> unavailable(JdbcCatalogImages.Unavailable error) {
        return ResponseEntity.status(error.pending() ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.NOT_FOUND)
                .cacheControl(CacheControl.noStore()).build();
    }

    private ResponseEntity<SignedImage> signed(String url) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new SignedImage(url));
    }

    record ProductDetails(PublicAuctionProduct product) { }
    record ImageList(List<UUID> imageIds) { }
    record SignedImage(String signedUrl) { }
}
