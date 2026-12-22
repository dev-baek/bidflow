package com.bidflow.runtime;
import com.bidflow.application.bid.*;
import com.bidflow.domain.bid.WonAmount;
import com.bidflow.runtime.bid.request.dto.BidRequestErrorResponse;
import com.bidflow.runtime.bid.request.dto.SubmitBidRequest;
import com.bidflow.runtime.bid.request.dto.SubmitBidResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import java.util.Map;
import java.security.Principal;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auctions")
class BidRequestController {
    private static final Logger log = LoggerFactory.getLogger(BidRequestController.class);
    private final BidRequestIdempotencyService service;
    private MemberAccounts members;
    BidRequestController(BidRequestIdempotencyService service) { this.service = service; }
    @Autowired(required = false)
    void setMemberAccounts(MemberAccounts members) { this.members = members; }
    @PostMapping("/{auctionId}/bid-requests")
    @ResponseStatus(HttpStatus.ACCEPTED)
    SubmitBidResponse create(Principal actor, @RequestHeader("Idempotency-Key") String key, @PathVariable UUID auctionId,
            @RequestBody SubmitBidRequest request, HttpServletRequest servletRequest) {
        if (key.isBlank()) throw new IllegalArgumentException("invalid request headers");
        var command = new BidRequestCommand(auctionId, request.bidKind(), WonAmountJson.read(request.amount()));
        String correlationId = MDC.get("correlationId");
        String requestCorrelationId = correlationId == null ? UUID.randomUUID().toString() : correlationId;
        String bidder = actor.getName();
        var timing = (BidIngressTiming) servletRequest.getAttribute(BidIngressTiming.ATTRIBUTE);
        UUID bidRequestId = null;
        if (timing != null) timing.beginReceive();
        try {
            bidRequestId = members == null ? service.receive(bidder, key, requestCorrelationId, command)
                    : members.trade(bidder, () -> service.receive(bidder, key, requestCorrelationId, command));
        } finally {
            if (timing != null) timing.endReceive(bidRequestId);
        }
        try (LogContext.Scope ignored = LogContext.fields(Map.of("event", "bid.request.received", "bidRequestId", bidRequestId.toString(), "auctionId", auctionId.toString(), "outcome", "RECEIVED"))) {
            log.info("bid request received");
        }
        return new SubmitBidResponse(bidRequestId, "RECEIVED");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    BidRequestErrorResponse invalid() { return new BidRequestErrorResponse("INVALID_BID_REQUEST"); }
    @ExceptionHandler(WonAmount.Invalid.class) @ResponseStatus(HttpStatus.BAD_REQUEST)
    BidRequestErrorResponse invalidAmount() { return new BidRequestErrorResponse("INVALID_WON_AMOUNT"); }
    @ExceptionHandler(BidRequestPayloadMismatchException.class) @ResponseStatus(HttpStatus.CONFLICT)
    BidRequestErrorResponse payloadMismatch() { return new BidRequestErrorResponse("IDEMPOTENCY_KEY_PAYLOAD_MISMATCH"); }
    @ExceptionHandler(OwnAuctionBidForbiddenException.class) @ResponseStatus(HttpStatus.FORBIDDEN)
    BidRequestErrorResponse ownAuctionBid() { return new BidRequestErrorResponse("OWN_AUCTION_BID_FORBIDDEN"); }
}
