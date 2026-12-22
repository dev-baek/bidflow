package com.bidflow.runtime;

import com.bidflow.application.listing.IdentifierGenerator;
import com.bidflow.application.listing.ListingRegistrationCommand;
import com.bidflow.application.listing.ListingRegistrationResult;
import com.bidflow.application.listing.ListingRegistrationService;
import com.bidflow.application.listing.ListingRegistrationUnavailableException;
import com.bidflow.application.listing.UploadNotReadyException;
import com.bidflow.domain.bid.WonAmount;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.security.Principal;

@RestController
@RequestMapping("/api/v1/listings")
class ListingController {
    private final ListingRegistrationService service; private final IdentifierGenerator ids; private final Clock clock;
    private MemberAccounts members;
    ListingController(ListingRegistrationService service, IdentifierGenerator ids, Clock clock) { this.service = service; this.ids = ids; this.clock = clock; }
    @Autowired(required = false)
    void setMemberAccounts(MemberAccounts members) { this.members = members; }
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ListingResponse create(Principal actor, @RequestHeader("Idempotency-Key") String key, @RequestBody CreateListingRequest request) {
        long startingPrice = WonAmountJson.read(request.startingPrice());
        var command = new ListingRegistrationCommand(key, request.title(), request.description(), request.categoryId(),
                request.conditionGrade(), startingPrice, request.startsAt(), request.endsAt(),
                request.images().stream().map(ImageRequest::uploadId).toList());
        ListingRegistrationResult result = members == null ? service.register(command, actor.getName(), Instant.now(clock), ids)
                : members.trade(actor.getName(), () -> service.register(command, actor.getName(), Instant.now(clock), ids));
        return new ListingResponse(result.productId(), result.auctionId(), result.auctionStatus());
    }
    record CreateListingRequest(String title, String description, String categoryId, String conditionGrade, JsonNode startingPrice, Instant startsAt, Instant endsAt, List<ImageRequest> images) {}
    record ImageRequest(UUID uploadId) {}
    record ListingResponse(UUID productId, UUID auctionId, String status) {}

    @ExceptionHandler(UploadNotReadyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    ListingError uploadNotReady() { return new ListingError("UPLOAD_NOT_READY"); }

    @ExceptionHandler(ListingRegistrationUnavailableException.class)
    ResponseEntity<ListingError> registrationUnavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                .body(new ListingError("LISTING_REGISTRATION_UNAVAILABLE"));
    }

    @ExceptionHandler(WonAmount.Invalid.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ListingError invalidAmount() { return new ListingError("INVALID_WON_AMOUNT"); }

    record ListingError(String code) {}
}
