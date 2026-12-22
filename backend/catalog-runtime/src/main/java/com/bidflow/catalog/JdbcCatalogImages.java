package com.bidflow.catalog;

import com.bidflow.application.auction.PublicAuctionProduct;
import com.bidflow.application.auction.SellerProductEdit;
import java.util.HashSet;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.bidflow.application.storage.ObjectStorage;
import com.bidflow.application.storage.ProductImagePolicy;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

final class JdbcCatalogImages {
    private final JdbcTemplate jdbc;
    private final ObjectStorage storage;
    private final TransactionTemplate transaction;

    JdbcCatalogImages(DataSource source, ObjectStorage storage) {
        this.jdbc = new JdbcTemplate(source);
        this.storage = storage;
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    List<UUID> imageIds(UUID auctionId) { return imageIds(auctionId, null); }

    List<UUID> imageIds(UUID auctionId, UUID revision) {
        return album(publishedProduct(auctionId), revision).stream().map(Photo::id).toList();
    }

    Optional<String> signedUrl(UUID auctionId, UUID imageId) { return signedUrl(auctionId, imageId, null); }

    Optional<String> signedUrl(UUID auctionId, UUID imageId, UUID revision) {
        return album(publishedProduct(auctionId), revision).stream().filter(photo -> photo.id().equals(imageId))
                .findFirst().flatMap(photo -> signAvailableImage(photo.key()));
    }

    Optional<String> thumbnail(UUID auctionId) { return thumbnail(auctionId, null); }

    Optional<String> thumbnail(UUID auctionId, UUID revision) {
        return album(publishedProduct(auctionId), revision).stream().findFirst()
                .flatMap(photo -> Optional.ofNullable(photo.thumbnail()).flatMap(this::signAvailableImage)
                        .or(() -> signAvailableImage(photo.key())));
    }

    void stage(UUID auctionId, UUID previous, UUID revision, String seller, SellerProductEdit edit) {
        String description = edit.validatedDescription();
        Binding binding = owned(auctionId, seller);
        var existing = album(binding, previous);
        var photos = edit.images().stream().map(image -> {
            if (image.imageId() != null) return existing.stream().filter(photo -> photo.id().equals(image.imageId()))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("unknown image"));
            String key = SellerProductEdit.uploadKey(seller, image.uploadId(), storage);
            return new Photo(UUID.randomUUID(), key, null);
        }).toList();
        if (new HashSet<>(photos.stream().map(Photo::key).toList()).size() != photos.size()) {
            throw new IllegalArgumentException("duplicate images");
        }
        transaction.executeWithoutResult(status -> {
            jdbc.update("insert into catalog_product_revision values (?, ?, ?)", revision, binding.productId(), description);
            for (int i = 0; i < photos.size(); i++) {
                var photo = photos.get(i);
                jdbc.update("insert into catalog_product_revision_image values (?, ?, ?, ?, ?)",
                        revision, photo.id(), photo.key(), photo.thumbnail(), i);
            }
        });
    }

    void copy(UUID auctionId, UUID revision, String seller, UUID imageId, UUID uploadId) {
        var photo = album(owned(auctionId, seller), revision).stream().filter(item -> item.id().equals(imageId))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("unknown image"));
        storage.copyListingImage(photo.key(), SellerProductEdit.key(seller, uploadId));
    }

    void copyLegacy(String seller, String source, UUID upload) {
        String target = SellerProductEdit.key(seller, upload);
        String prefix = target.substring(0, target.lastIndexOf('/') + 1);
        if (!source.startsWith(prefix)) throw new IllegalArgumentException("invalid source");
        UUID.fromString(source.substring(prefix.length()));
        storage.copyListingImage(source, target);
    }

    private Binding owned(UUID auctionId, String seller) {
        var binding = publishedProduct(auctionId);
        if (!binding.seller().equals(seller)) throw new Unavailable(false);
        return binding;
    }

    private List<Photo> album(Binding binding, UUID revision) {
        if (revision != null) description(binding.productId(), revision);
        String query = revision == null
                ? "select image_id, object_key, thumbnail_object_key from catalog_product_image where product_id=?"
                : "select image_id, object_key, thumbnail_object_key from catalog_product_revision_image where revision_id=?";
        return jdbc.query(query + " order by display_order", (row, i) ->
                new Photo(row.getObject(1, UUID.class), row.getString(2), row.getString(3)),
                revision == null ? binding.productId() : revision);
    }

    private String description(UUID productId, UUID revision) {
        return jdbc.queryForList("select description from catalog_product_revision where product_id=? and revision_id=?",
                String.class, productId, revision).stream().findFirst().orElseThrow(() -> new Unavailable(false));
    }

    private Optional<String> signAvailableImage(String key) {
        return storage.headObject(key).filter(ProductImagePolicy::accepts)
                .map(object -> storage.presignRead(key).toString());
    }

    PublicAuctionProduct product(UUID auctionId) {
        return product(auctionId, null);
    }

    PublicAuctionProduct product(UUID auctionId, UUID revision) {
        var binding = publishedProduct(auctionId);
        var product = binding.product();
        return revision == null ? product : new PublicAuctionProduct(product.categoryId(), product.conditionGrade(),
                description(binding.productId(), revision));
    }

    private Binding publishedProduct(UUID auctionId) {
        var binding = jdbc.query("""
                select r.product_id, r.state, p.status, p.category_id, p.condition_grade, p.description, p.seller_id
                from catalog_registration r join catalog_product p on p.product_id=r.product_id
                where r.auction_id=?
                """, (rs, row) -> new Binding(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        new PublicAuctionProduct(rs.getString(4), rs.getString(5), rs.getString(6)), rs.getString(7)), auctionId)
                .stream().findFirst().orElseThrow(() -> new Unavailable(false));
        if (binding.state().equals("PENDING")) throw new Unavailable(true);
        if (!binding.state().equals("CREATED") || !binding.productStatus().equals("PUBLISHED")) throw new Unavailable(false);
        return binding;
    }

    private record Binding(UUID productId, String state, String productStatus, PublicAuctionProduct product, String seller) { }
    private record Photo(UUID id, String key, String thumbnail) { }
    static final class Unavailable extends RuntimeException {
        private final boolean pending;
        Unavailable(boolean pending) { this.pending = pending; }
        boolean pending() { return pending; }
    }
}
