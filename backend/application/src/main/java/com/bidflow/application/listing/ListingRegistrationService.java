package com.bidflow.application.listing;

import com.bidflow.domain.bid.WonAmount;

import com.bidflow.application.storage.ObjectStorage;
import com.bidflow.application.storage.ProductImagePolicy;
import com.bidflow.domain.listing.Auction;
import com.bidflow.domain.listing.AuctionDraft;
import com.bidflow.domain.listing.ConditionGrade;
import com.bidflow.domain.listing.ListingAuctionRules;
import com.bidflow.domain.listing.ProductDraft;
import com.bidflow.domain.listing.ProductStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

public final class ListingRegistrationService {
    private final ListingRegistrationRepository repository;
    private final ObjectStorage objectStorage;

    public ListingRegistrationService(ListingRegistrationRepository repository, ObjectStorage objectStorage) {
        this.repository = repository;
        this.objectStorage = objectStorage;
    }

    public ListingRegistrationResult register(
            ListingRegistrationCommand command,
            String sellerId,
            Instant now,
            IdentifierGenerator identifiers
    ) {
        WonAmount.require(command.startingPrice());
        String payloadHash = LegacyListingFingerprint.hash(command);
        var existing = repository.findIdempotency(sellerId, command.idempotencyKey());
        if (existing.isPresent()) {
            if (!existing.get().payloadHash().equals(payloadHash)) {
                throw new IdempotencyConflictException();
            }
            return existing.get().result();
        }

        List<String> objectKeys = command.uploadIds().stream()
                .map(uploadId -> "products/" + sellerId + "/" + uploadId)
                .toList();
        if (objectKeys.stream().anyMatch(key -> objectStorage.headObject(key).filter(ProductImagePolicy::accepts).isEmpty())) {
            throw new UploadNotReadyException();
        }

        ProductDraft product = new ProductDraft(
                command.title(), command.description(), command.categoryId(), ConditionGrade.valueOf(command.conditionGrade()), objectKeys
        );
        if (!ListingAuctionRules.validateProduct(product).isSuccess()) {
            throw new IllegalArgumentException("invalid product");
        }
        UUID productId = identifiers.nextUuid();
        UUID auctionId = identifiers.nextUuid();
        Auction auction = ListingAuctionRules.createAuction(
                ProductStatus.PUBLISHED,
                new AuctionDraft(auctionId, productId, sellerId, command.startingPrice(), command.startsAt(), command.endsAt()),
                now
        ).value().orElseThrow(() -> new IllegalArgumentException("invalid auction"));
        ListingRegistrationResult result = new ListingRegistrationResult(productId, auctionId, auction.status().name());
        List<ListingImageRegistration> images = IntStream.range(0, objectKeys.size())
                .mapToObj(index -> new ListingImageRegistration(identifiers.nextUuid(), objectKeys.get(index), index))
                .toList();
        OutboxRegistration outbox = new OutboxRegistration(
                identifiers.nextUuid(), productId, command.idempotencyKey(), "ListingPublished",
                listingPublishedPayload(productId, sellerId, product, now), now
        );
        repository.save(new NewListingRegistration(sellerId, command.idempotencyKey(), payloadHash, result, product, auction, images, outbox));
        return result;
    }

    private static String listingPublishedPayload(UUID productId, String sellerId, ProductDraft product, Instant publishedAt) {
        return "{\"productId\":\"" + productId
                + "\",\"sellerId\":\"" + jsonText(sellerId)
                + "\",\"title\":\"" + jsonText(product.title())
                + "\",\"categoryId\":\"" + jsonText(product.categoryId())
                + "\",\"publishedAt\":\"" + publishedAt
                + "\",\"listingVersion\":1}";
    }

    private static String jsonText(String value) {
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
