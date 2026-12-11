package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcBidRequestRepository;
import java.security.Principal;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PrivateBidRequestResultController {
    private final JdbcBidRequestRepository requests;

    PrivateBidRequestResultController(JdbcBidRequestRepository requests) {
        this.requests = requests;
    }

    @GetMapping("/api/v1/bid-requests/{bidRequestId}")
    ResponseEntity<JdbcBidRequestRepository.BidRequestResult> get(@PathVariable UUID bidRequestId, Principal bidder) {
        var cache = CacheControl.noStore();
        if (bidder == null) return ResponseEntity.status(401).cacheControl(cache).build();
        return requests.findResultForBidder(bidRequestId, bidder.getName())
                .map(result -> ResponseEntity.ok().cacheControl(cache).body(result))
                .orElseGet(() -> ResponseEntity.notFound().cacheControl(cache).build());
    }
}
