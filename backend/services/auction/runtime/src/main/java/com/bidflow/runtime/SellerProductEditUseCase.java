package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcSellerAuctions;
import com.bidflow.adapters.persistence.JdbcSellerAuctions.Result;
import com.bidflow.application.auction.SellerProductEdit;
import com.bidflow.application.storage.ObjectStorage;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

final class SellerProductEditUseCase {
    private final JdbcSellerAuctions auctions;
    private final MemberAccounts members;
    private final Clock clock;
    private final Optional<CatalogPublicAuctionRoute> catalog;
    private final ObjectStorage storage;

    SellerProductEditUseCase(JdbcSellerAuctions auctions, MemberAccounts members, Clock clock,
                             Optional<CatalogPublicAuctionRoute> catalog, ObjectStorage storage) {
        this.auctions = auctions;
        this.members = members;
        this.clock = clock;
        this.catalog = catalog;
        this.storage = storage;
    }

    Result edit(UUID auctionId, String seller, long version, SellerProductEdit edit, Supplier<String> correlationId) {
        var entry = auctions.find(auctionId, seller).orElse(null);
        if (entry == null) return Result.NOT_FOUND;
        if (!entry.editableAt(clock.instant())) return Result.NOT_EDITABLE;
        if (entry.auction().version() != version) return Result.VERSION_MISMATCH;

        members.checkTrade(seller);
        String description = edit.validatedDescription();
        UUID revision = entry.catalogMedia() ? UUID.randomUUID() : null;
        List<JdbcSellerAuctions.Photo> photos = revision == null ? legacyPhotos(entry, seller, edit) : List.of();
        if (revision != null) {
            catalog.orElseThrow(CatalogPublicAuctionRoute.Unavailable::new)
                    .stage(auctionId, seller, entry.revision(), revision, edit);
        }
        return members.trade(seller, () -> auctions.updateProduct(
                auctionId, seller, version, description, photos, revision, correlationId.get()));
    }

    private List<JdbcSellerAuctions.Photo> legacyPhotos(JdbcSellerAuctions.Entry entry, String seller, SellerProductEdit edit) {
        var existing = auctions.photos(entry.auction().productId());
        var selected = edit.images().stream().map(image -> {
            if (image.imageId() == null) return new JdbcSellerAuctions.Photo(
                    UUID.randomUUID(), SellerProductEdit.uploadKey(seller, image.uploadId(), storage));
            return existing.stream().filter(photo -> photo.id().equals(image.imageId()))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("unknown image"));
        }).toList();
        if (new HashSet<>(selected.stream().map(JdbcSellerAuctions.Photo::objectKey).toList()).size() != selected.size()) {
            throw new IllegalArgumentException("duplicate images");
        }
        return selected;
    }
}
