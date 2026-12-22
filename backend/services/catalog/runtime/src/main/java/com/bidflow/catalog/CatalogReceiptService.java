package com.bidflow.catalog;

import com.bidflow.application.listing.IdentifierGenerator;
import com.bidflow.application.listing.IdempotencyConflictException;
import com.bidflow.application.listing.LegacyListingFingerprint;
import com.bidflow.application.listing.ListingRegistrationCommand;
import com.bidflow.application.listing.UploadNotReadyException;
import com.bidflow.application.storage.ObjectStorage;
import com.bidflow.application.storage.ProductImagePolicy;
import com.bidflow.application.storage.StoredObject;
import com.bidflow.domain.listing.AuctionDraft;
import com.bidflow.domain.listing.ConditionGrade;
import com.bidflow.domain.listing.ListingAuctionRules;
import com.bidflow.domain.listing.ProductDraft;
import com.bidflow.domain.listing.ProductStatus;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

final class CatalogReceiptService {
    private final JdbcCatalogReceiptStore store;
    private final ObjectStorage storage;

    CatalogReceiptService(JdbcCatalogReceiptStore store, ObjectStorage storage) {
        this.store = store;
        this.storage = storage;
    }

    Submission accept(ListingRegistrationCommand command, String seller, Instant now, IdentifierGenerator ids) {
        String key = command.idempotencyKey();
        validateIdentity(seller, key);
        String hash = fingerprint(command);
        var previous = store.find(seller, key);
        if (previous.isPresent()) return sameReceipt(previous.get(), command, hash);

        List<String> objects = command.uploadIds().stream().map(id -> "products/" + seller + "/" + id).toList();
        var product = ListingAuctionRules.validateProduct(new ProductDraft(command.title(), command.description(),
                command.categoryId(), ConditionGrade.valueOf(command.conditionGrade()), objects)).value()
                .filter(draft -> draft.categoryId().length() <= 64)
                .orElseThrow(() -> new IllegalArgumentException("invalid product"));
        UUID registrationId = ids.nextUuid();
        UUID productId = ids.nextUuid();
        var draft = new AuctionDraft(ids.nextUuid(), productId, seller, command.startingPrice(), command.startsAt(), command.endsAt());
        if (!ListingAuctionRules.createAuction(ProductStatus.PUBLISHED, draft, now).isSuccess()) {
            throw new IllegalArgumentException("invalid auction");
        }
        StoredObject first = requirePhoto(objects.getFirst());
        for (int index = 1; index < objects.size(); index++) requirePhoto(objects.get(index));
        String thumbnail = storage.createListingThumbnail(first).orElse(null);
        return sameReceipt(store.accept(key, hash, registrationId, product, draft, now, ids, thumbnail), command, hash);
    }

    private StoredObject requirePhoto(String key) {
        return storage.headObject(key).filter(ProductImagePolicy::accepts).orElseThrow(UploadNotReadyException::new);
    }

    Optional<CatalogReceipt> find(String seller, String key) {
        validateIdentity(seller, key);
        return store.find(seller, key).map(JdbcCatalogReceiptStore.StoredReceipt::receipt);
    }

    private static Submission sameReceipt(JdbcCatalogReceiptStore.StoredReceipt existing,
                                          ListingRegistrationCommand command, String catalogHash) {
        boolean legacy = existing.hashVersion() == 1;
        String hash = legacy ? LegacyListingFingerprint.hash(command) : catalogHash;
        if (!existing.hash().equals(hash)) throw new IdempotencyConflictException();
        return new Submission(existing.receipt(), legacy);
    }

    record Submission(CatalogReceipt receipt, boolean legacyReplay) { }

    private static void validateIdentity(String seller, String key) {
        if (seller == null || seller.isBlank() || seller.length() > 128 || key == null || key.isBlank() || key.length() > 128) {
            throw new IllegalArgumentException("invalid seller or registration key");
        }
    }

    static String fingerprint(ListingRegistrationCommand command) {
        var values = List.of(command.title().trim(), command.description().trim(), command.categoryId().trim(),
                command.conditionGrade(), Long.toString(command.startingPrice()), command.startsAt().toString(),
                command.endsAt().toString(), command.uploadIds().toString());
        var canonical = new StringBuilder();
        values.forEach(value -> canonical.append(value.length()).append(':').append(value));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
