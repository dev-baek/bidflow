package com.bidflow.catalog;

import com.bidflow.application.auction.PublicAuctionProduct;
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

    JdbcCatalogImages(DataSource source, ObjectStorage storage) {
        this.jdbc = new JdbcTemplate(source);
        this.storage = storage;
    }

    List<UUID> imageIds(UUID auctionId) {
        UUID productId = publishedProduct(auctionId).productId();
        return jdbc.queryForList("""
                select image_id from catalog_product_image
                where product_id=? order by display_order
                """, UUID.class, productId);
    }

    Optional<String> signedUrl(UUID auctionId, UUID imageId) {
        UUID productId = publishedProduct(auctionId).productId();
        return jdbc.queryForList("""
                select object_key from catalog_product_image
                where product_id=? and image_id=?
                """, String.class, productId, imageId).stream().findFirst().flatMap(this::signAvailableImage);
    }

    Optional<String> thumbnail(UUID auctionId) {
        UUID productId = publishedProduct(auctionId).productId();
        return jdbc.query("""
                select object_key, thumbnail_object_key from catalog_product_image
                where product_id=? order by display_order limit 1
                """, (row, index) -> new ThumbnailKeys(row.getString(1), row.getString(2)), productId)
                .stream().findFirst().flatMap(keys -> Optional.ofNullable(keys.derivative()).flatMap(this::signAvailableImage)
                        .or(() -> signAvailableImage(keys.original())));
    }

    private Optional<String> signAvailableImage(String key) {
        return storage.headObject(key).filter(ProductImagePolicy::accepts)
                .map(object -> storage.presignRead(key).toString());
    }

    PublicAuctionProduct product(UUID auctionId) {
        return publishedProduct(auctionId).product();
    }

    private Binding publishedProduct(UUID auctionId) {
        var binding = jdbc.query("""
                select r.product_id, r.state, p.status, p.category_id, p.condition_grade, p.description
                from catalog_registration r join catalog_product p on p.product_id=r.product_id
                where r.auction_id=?
                """, (rs, row) -> new Binding(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        new PublicAuctionProduct(rs.getString(4), rs.getString(5), rs.getString(6))), auctionId)
                .stream().findFirst().orElseThrow(() -> new Unavailable(false));
        if (binding.state().equals("PENDING")) throw new Unavailable(true);
        if (!binding.state().equals("CREATED") || !binding.productStatus().equals("PUBLISHED")) throw new Unavailable(false);
        return binding;
    }

    private record Binding(UUID productId, String state, String productStatus, PublicAuctionProduct product) { }
    private record ThumbnailKeys(String original, String derivative) { }
    static final class Unavailable extends RuntimeException {
        private final boolean pending;
        Unavailable(boolean pending) { this.pending = pending; }
        boolean pending() { return pending; }
    }
}
