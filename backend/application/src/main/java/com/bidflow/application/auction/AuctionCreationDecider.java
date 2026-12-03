package com.bidflow.application.auction;

import com.bidflow.domain.listing.Auction;
import com.bidflow.domain.listing.AuctionDraft;
import com.bidflow.domain.listing.ListingAuctionRules;
import com.bidflow.domain.listing.ProductStatus;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public final class AuctionCreationDecider {
    private AuctionCreationDecider() { }

    public static Outcome decide(Request request, Instant now, Optional<Outcome> previous) {
        if (previous.isPresent()) {
            Outcome stored = previous.get();
            if (!stored.request().equals(request)) throw new IllegalArgumentException("conflicting auction creation request");
            return stored;
        }

        if (request.acceptedAt().isAfter(now.plusSeconds(60))) throw new IllegalArgumentException("invalid auction acceptance time");
        var validation = ListingAuctionRules.createAuction(ProductStatus.PUBLISHED, request.draft(), request.acceptedAt());
        if (!validation.isSuccess()) return new Rejected(request, Reason.INVALID_SCHEDULE);
        if (!now.isBefore(request.draft().startsAt())) return new Rejected(request, Reason.START_TIME_PASSED);
        return new Created(request, validation.value().orElseThrow());
    }

    public record Request(UUID registrationId, AuctionDraft draft, String title, String categoryId, boolean hasThumbnail, Instant acceptedAt) { }
    public sealed interface Outcome permits Created, Rejected { Request request(); }
    public record Created(Request request, Auction auction) implements Outcome { }
    public record Rejected(Request request, Reason reason) implements Outcome { }
    public enum Reason { INVALID_SCHEDULE, START_TIME_PASSED }
}
