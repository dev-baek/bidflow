package com.bidflow.catalog;

import com.bidflow.application.listing.IdempotencyConflictException;
import com.bidflow.application.listing.ListingRegistrationCommand;
import com.bidflow.application.listing.ListingRegistrationUnavailableException;
import com.bidflow.application.listing.UploadNotReadyException;
import com.bidflow.application.storage.ObjectStorage;
import com.bidflow.application.storage.PresignUploadCommand;
import com.bidflow.application.storage.ProductImagePolicy;
import com.bidflow.domain.bid.WonAmount;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class CatalogController {
    private static final Pattern LOCAL_ACTOR = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._@-]{0,127}");
    private final CatalogReceiptService receipts;
    private final ObjectStorage storage;
    private final Optional<CatalogCutoverGuard> guard;

    CatalogController(CatalogReceiptService receipts, ObjectStorage storage, Optional<CatalogCutoverGuard> guard) {
        this.receipts = receipts;
        this.storage = storage;
        this.guard = guard;
    }

    @PostMapping("/api/v1/uploads/presign")
    ResponseEntity<UploadResponse> upload(HttpServletRequest http, @RequestBody UploadRequest request) {
        guard.ifPresent(gate -> gate.require(http, true));
        String seller = actor(http);
        if (!ProductImagePolicy.allowsContentType(request.contentType()) || !ProductImagePolicy.allowsLength(request.contentLength())) {
            throw new IllegalArgumentException("invalid image policy");
        }
        UUID id = UUID.randomUUID();
        var upload = storage.presignUpload(new PresignUploadCommand(seller, request.contentType(), request.contentLength(), id, Instant.now()));
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(new UploadResponse(
                id, upload.objectKey(), upload.uploadUrl().toString(), upload.requiredHeaders(), upload.expiresAt()));
    }

    @PostMapping("/api/v1/listings")
    ResponseEntity<?> accept(HttpServletRequest http, @RequestHeader("Idempotency-Key") String key,
                             @RequestBody CreateRequest request) {
        guard.ifPresent(gate -> gate.require(http, true));
        String seller = actor(http);
        JsonNode price = request.startingPrice();
        if (price == null || !price.isIntegralNumber() || !price.canConvertToLong()) throw new WonAmount.Invalid();
        long amount = WonAmount.require(price.longValue());
        if (request.title() == null || request.description() == null || request.categoryId() == null
                || request.conditionGrade() == null || request.startsAt() == null || request.endsAt() == null
                || request.images() == null || request.images().stream().anyMatch(image -> image == null || image.uploadId() == null)) {
            throw new IllegalArgumentException("missing listing input");
        }
        var result = receipts.accept(new ListingRegistrationCommand(key, request.title(), request.description(), request.categoryId(),
                request.conditionGrade(), amount, request.startsAt(), request.endsAt(),
                request.images().stream().map(ImageRequest::uploadId).toList()), seller, Instant.now(), UUID::randomUUID);
        var receipt = result.receipt();
        if (result.legacyReplay()) {
            // The legacy POST stored this original response, not the auction's live state.
            return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                    .body(new LegacyListingResponse(receipt.productId(), receipt.auctionId(), "SCHEDULED"));
        }
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(receipt);
    }

    @GetMapping("/api/v1/me/listing-registration")
    ResponseEntity<CatalogReceipt> status(HttpServletRequest http, @RequestHeader("Idempotency-Key") String key) {
        guard.ifPresent(gate -> gate.require(http, false));
        return receipts.find(actor(http), key).map(receipt -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    private String actor(HttpServletRequest request) {
        String value = request.getHeader("X-Actor-Id");
        if (value == null || !LOCAL_ACTOR.matcher(value).matches()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (guard.filter(CatalogCutoverGuard::aws).isPresent()
                && java.util.Collections.list(request.getHeaders("X-Actor-Id")).size() != 1) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        return value;
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    ErrorResponse conflict() { return new ErrorResponse("IDEMPOTENCY_KEY_PAYLOAD_MISMATCH"); }

    @ExceptionHandler(ListingRegistrationUnavailableException.class)
    ResponseEntity<ErrorResponse> registrationUnavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                .body(new ErrorResponse("LISTING_REGISTRATION_UNAVAILABLE"));
    }

    @ExceptionHandler(UploadNotReadyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    ErrorResponse uploadNotReady() { return new ErrorResponse("UPLOAD_NOT_READY"); }

    @ExceptionHandler(JdbcCatalogReceiptStore.RegistrationFrozen.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    ErrorResponse memberInactive() { return new ErrorResponse("ACCOUNT_INACTIVE"); }

    @ExceptionHandler(WonAmount.Invalid.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ErrorResponse invalidAmount() { return new ErrorResponse("INVALID_WON_AMOUNT"); }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ErrorResponse invalidRequest() { return new ErrorResponse("INVALID_CATALOG_REQUEST"); }

    record UploadRequest(String contentType, long contentLength) { }
    record UploadResponse(UUID uploadId, String objectKey, String uploadUrl, Map<String, String> requiredHeaders, Instant expiresAt) { }
    record CreateRequest(String title, String description, String categoryId, String conditionGrade,
                         JsonNode startingPrice, Instant startsAt, Instant endsAt, List<ImageRequest> images) { }
    record ImageRequest(UUID uploadId) { }
    record LegacyListingResponse(UUID productId, UUID auctionId, String status) { }
    record ErrorResponse(String code) { }
}
