package com.bidflow.catalog;

import com.bidflow.application.auction.SellerProductEdit;
import com.bidflow.application.listing.ListingRegistrationUnavailableException;
import com.bidflow.catalog.media.dto.CopyCatalogImageRequest;
import com.bidflow.catalog.media.dto.ProductDetailsResponse;
import com.bidflow.catalog.media.dto.ProductDetailsView;
import com.bidflow.catalog.media.dto.ProductEditRequest;
import com.bidflow.catalog.media.dto.ProductImagesResponse;
import com.bidflow.catalog.media.dto.SignedImageResponse;
import com.bidflow.catalog.media.dto.StageProductRevisionRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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
    ResponseEntity<ProductImagesResponse> list(@PathVariable UUID auctionId, @RequestParam(required = false) UUID revision, HttpServletRequest request) {
        requireCaller(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new ProductImagesResponse(images.imageIds(auctionId, revision)));
    }

    @GetMapping("/images/{imageId}")
    ResponseEntity<SignedImageResponse> image(@PathVariable UUID auctionId, @PathVariable UUID imageId, @RequestParam(required = false) UUID revision, HttpServletRequest request) {
        requireCaller(request);
        return images.signedUrl(auctionId, imageId, revision).map(this::signed)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/images/thumbnail")
    ResponseEntity<SignedImageResponse> thumbnail(@PathVariable UUID auctionId, @RequestParam(required = false) UUID revision, HttpServletRequest request) {
        requireCaller(request);
        return images.thumbnail(auctionId, revision).map(this::signed)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/product")
    ResponseEntity<ProductDetailsResponse> product(@PathVariable UUID auctionId, @RequestParam(required = false) UUID revision, HttpServletRequest request) {
        requireCaller(request);
        var product = images.product(auctionId, revision);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new ProductDetailsResponse(
                new ProductDetailsView(product.categoryId(), product.conditionGrade(), product.description())));
    }

    @PostMapping("/product-revisions")
    ResponseEntity<Void> stage(@PathVariable UUID auctionId, @RequestBody StageProductRevisionRequest input, HttpServletRequest request) {
        requireWriteCaller(request);
        images.stage(auctionId, input.previous(), input.revision(), input.seller(), toProductEdit(input.edit()));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/image-copies")
    ResponseEntity<Void> copy(@PathVariable UUID auctionId, @RequestBody CopyCatalogImageRequest input, HttpServletRequest request) {
        requireWriteCaller(request);
        if (input.legacySource() == null) {
            images.copy(auctionId, input.revision(), input.seller(), input.imageId(), input.uploadId());
        } else {
            images.copyLegacy(input.seller(), input.legacySource(), input.uploadId());
        }
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static SellerProductEdit toProductEdit(ProductEditRequest edit) {
        if (edit == null) return null;
        var requestedImages = edit.images();
        var edits = requestedImages == null ? null : requestedImages.stream()
                .map(image -> image == null ? null : new SellerProductEdit.Image(image.imageId(), image.uploadId()))
                .toList();
        return new SellerProductEdit(edit.description(), edits);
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

    private ResponseEntity<SignedImageResponse> signed(String url) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new SignedImageResponse(url));
    }
}
