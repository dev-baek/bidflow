package com.bidflow.runtime;

import com.bidflow.application.auction.PublicAuctionImages;
import java.net.URI;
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
@RequestMapping("/api/v1/auctions/{auctionId}/images")
class PublicAuctionImagesController {
    private final PublicAuctionImages images;
    private final Optional<CatalogPublicAuctionRoute> catalog;

    PublicAuctionImagesController(PublicAuctionImages images, Optional<CatalogPublicAuctionRoute> catalog) {
        this.images = images;
        this.catalog = catalog;
    }

    @GetMapping
    ResponseEntity<ImageList> list(@PathVariable UUID auctionId) {
        return catalog.filter(route -> route.serves(auctionId)).map(route -> route.list(auctionId))
                .orElseGet(() -> images.imageIds(auctionId))
                .map(ids -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new ImageList(ids)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/{imageId}")
    ResponseEntity<Void> read(@PathVariable UUID auctionId, @PathVariable UUID imageId) {
        return redirect(catalog.filter(route -> route.serves(auctionId)).map(route -> route.read(auctionId, imageId))
                .orElseGet(() -> images.read(auctionId, imageId)));
    }

    @GetMapping("/thumbnail")
    ResponseEntity<Void> thumbnail(@PathVariable UUID auctionId) {
        return redirect(catalog.filter(route -> route.serves(auctionId)).map(route -> route.thumbnail(auctionId))
                .orElseGet(() -> images.thumbnail(auctionId)));
    }

    @ExceptionHandler(CatalogPublicAuctionRoute.Unavailable.class)
    ResponseEntity<Void> catalogUnavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore()).build();
    }

    private static ResponseEntity<Void> redirect(Optional<URI> location) {
        return location.map(uri -> ResponseEntity.status(HttpStatus.TEMPORARY_REDIRECT).location(uri)
                        .header("Referrer-Policy", "no-referrer").cacheControl(CacheControl.noStore()).<Void>build())
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    record ImageList(List<UUID> imageIds) {}
}
