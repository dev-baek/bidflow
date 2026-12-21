package com.bidflow.catalog;

import com.bidflow.application.auction.PublicAuctionProduct;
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

    CatalogImagesController(JdbcCatalogImages images, Optional<CatalogCutoverGuard> guard) {
        this.images = images;
        this.guard = guard.filter(CatalogCutoverGuard::aws);
    }

    @GetMapping("/images")
    ResponseEntity<ImageList> list(@PathVariable UUID auctionId, HttpServletRequest request) {
        requireCaller(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new ImageList(images.imageIds(auctionId)));
    }

    @GetMapping("/images/{imageId}")
    ResponseEntity<SignedImage> image(@PathVariable UUID auctionId, @PathVariable UUID imageId, HttpServletRequest request) {
        requireCaller(request);
        return images.signedUrl(auctionId, imageId).map(this::signed)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/images/thumbnail")
    ResponseEntity<SignedImage> thumbnail(@PathVariable UUID auctionId, HttpServletRequest request) {
        requireCaller(request);
        return images.thumbnail(auctionId).map(this::signed)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/product")
    ResponseEntity<ProductDetails> product(@PathVariable UUID auctionId, HttpServletRequest request) {
        requireCaller(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new ProductDetails(images.product(auctionId)));
    }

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
