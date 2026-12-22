package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcBidRequestRepository;
import com.bidflow.adapters.persistence.JdbcBidRequestRepository.BidRequestResult;
import com.bidflow.runtime.bid.request.dto.BidRequestResultResponse;
import java.security.Principal;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PrivateBidRequestResultController {
    private final JdbcBidRequestRepository requests;

    PrivateBidRequestResultController(JdbcBidRequestRepository requests) {
        this.requests = requests;
    }

    @GetMapping("/api/v1/bid-requests/{bidRequestId}")
    ResponseEntity<BidRequestResultResponse> get(@PathVariable UUID bidRequestId, Principal bidder) {
        var cache = CacheControl.noStore();
        if (bidder == null) return ResponseEntity.status(401).cacheControl(cache).build();
        return requests.findResultForBidder(bidRequestId, bidder.getName())
                .map(PrivateBidRequestResultController::toResponse)
                .map(result -> ResponseEntity.ok().cacheControl(cache).body(result))
                .orElseGet(() -> ResponseEntity.notFound().cacheControl(cache).build());
    }

    @GetMapping("/api/v1/me/auctions/{auctionId}/bid-request")
    ResponseEntity<BidRequestResultResponse> byKey(@PathVariable UUID auctionId, Principal bidder,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        var cache = CacheControl.noStore();
        if (bidder == null) return ResponseEntity.status(401).cacheControl(cache).build();
        if (key == null || key.isBlank() || key.length() > 128) return ResponseEntity.badRequest().cacheControl(cache).build();
        return requests.findResultForBidderByKey(auctionId, bidder.getName(), key)
                .map(PrivateBidRequestResultController::toResponse)
                .map(result -> ResponseEntity.ok().cacheControl(cache).body(result))
                .orElseGet(() -> ResponseEntity.notFound().cacheControl(cache).build());
    }

    private static BidRequestResultResponse toResponse(BidRequestResult result) {
        return new BidRequestResultResponse(result.bidRequestId(), result.auctionId(), result.status(), result.reason());
    }
}
