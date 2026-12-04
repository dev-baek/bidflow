package com.bidflow.catalog;

import java.util.List;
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
@RequestMapping("/internal/v1/auctions/{auctionId}/images")
class CatalogImagesController {
    private final JdbcCatalogImages images;

    CatalogImagesController(JdbcCatalogImages images) { this.images = images; }

    @GetMapping
    ResponseEntity<ImageList> list(@PathVariable UUID auctionId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new ImageList(images.imageIds(auctionId)));
    }

    @GetMapping("/{imageId}")
    ResponseEntity<SignedImage> image(@PathVariable UUID auctionId, @PathVariable UUID imageId) {
        return images.signedUrl(auctionId, imageId).map(this::signed)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/thumbnail")
    ResponseEntity<SignedImage> thumbnail(@PathVariable UUID auctionId) {
        return images.thumbnail(auctionId).map(this::signed)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    @ExceptionHandler(JdbcCatalogImages.Unavailable.class)
    ResponseEntity<Void> unavailable(JdbcCatalogImages.Unavailable error) {
        return ResponseEntity.status(error.pending() ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.NOT_FOUND)
                .cacheControl(CacheControl.noStore()).build();
    }

    private ResponseEntity<SignedImage> signed(String url) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new SignedImage(url));
    }

    record ImageList(List<UUID> imageIds) { }
    record SignedImage(String signedUrl) { }
}
