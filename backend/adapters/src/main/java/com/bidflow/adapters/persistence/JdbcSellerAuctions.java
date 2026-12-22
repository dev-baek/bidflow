package com.bidflow.adapters.persistence;

import com.bidflow.application.auction.PublicAuctionProduct;
import com.bidflow.domain.listing.Auction;
import com.bidflow.domain.listing.AuctionDraft;
import com.bidflow.domain.listing.AuctionStatus;
import com.bidflow.domain.listing.AuctionTransition;
import com.bidflow.domain.listing.ListingAuctionRules;
import com.bidflow.domain.listing.ProductStatus;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class JdbcSellerAuctions {
    private static final String SELECT = """
            select a.*, p.title, p.category_id, p.condition_grade, p.description, p.status as product_status,
                   (p.catalog_has_thumbnail is not null) as catalog_product, r.outcome,
                   (p.catalog_has_thumbnail is not null or exists (
                       select 1 from legacy_catalog_media m where m.auction_id = a.auction_id
                   )) as catalog_media
            from auction a join product p on p.product_id = a.product_id
            left join auction_result r on r.auction_id = a.auction_id
            where a.auction_id = ? and a.seller_id = ?
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public JdbcSellerAuctions(JdbcTemplate jdbc, TransactionTemplate transaction, Clock clock) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.clock = clock;
    }

    public record Entry(Auction auction, String title, PublicAuctionProduct product, ProductStatus productStatus,
                        boolean catalogProduct, boolean catalogMedia, UUID revision, String outcome) {
        public boolean unsold() {
            return auction.status() == AuctionStatus.ENDED && "UNSOLD".equals(outcome);
        }

        public boolean editableAt(Instant now) {
            return auction.status() == AuctionStatus.SCHEDULED && now.isBefore(auction.startsAt());
        }
    }

    public record Terms(long startingPrice, Instant startsAt, Instant endsAt) {}

    public enum Result { OK, NOT_FOUND, NOT_EDITABLE, VERSION_MISMATCH, INVALID_TERMS }

    public Optional<Entry> find(UUID id, String seller) {
        return read(id, seller, "");
    }

    public Result update(UUID id, String seller, long version, Terms terms, String correlationId) {
        return change(id, seller, version, terms, correlationId);
    }

    public Result cancel(UUID id, String seller, long version, String correlationId) {
        return change(id, seller, version, null, correlationId);
    }

    private Result change(UUID id, String seller, long version, Terms terms, String correlationId) {
        return transaction.execute(status -> {
            var entry = read(id, seller, " for no key update of a").orElse(null);
            if (entry == null) return Result.NOT_FOUND;
            Auction current = entry.auction();
            if (terms == null && current.status() == AuctionStatus.CANCELLED) return Result.OK;
            Instant now = clock.instant();
            if (!entry.editableAt(now)) return Result.NOT_EDITABLE;
            if (current.version() != version) return Result.VERSION_MISMATCH;

            if (terms == null) {
                var cancelled = ListingAuctionRules.transition(current, AuctionTransition.CANCEL, seller, now).value().orElseThrow();
                jdbc.update("update auction set status = ?, version = ?, updated_at = ? where auction_id = ?",
                        cancelled.status().name(), cancelled.version(), Timestamp.from(now), id);
            } else {
                var draft = new AuctionDraft(id, current.productId(), seller, terms.startingPrice(), terms.startsAt(), terms.endsAt());
                var validation = ListingAuctionRules.createAuction(entry.productStatus(), draft, now);
                if (!validation.violations().isEmpty()) return Result.INVALID_TERMS;
                jdbc.update("""
                        update auction set starting_price = ?, current_price = ?, starts_at = ?, ends_at = ?,
                                           version = version + 1, updated_at = ?
                        where auction_id = ?
                        """, terms.startingPrice(), terms.startingPrice(), Timestamp.from(terms.startsAt()),
                        Timestamp.from(terms.endsAt()), Timestamp.from(now), id);
            }
            JdbcSearchStateOutbox.append(jdbc, id, UUID.randomUUID(), correlationId, now);
            return Result.OK;
        });
    }

    public record Photo(UUID id, String objectKey) {}

    public List<Photo> photos(UUID product) {
        return jdbc.query("select image_id, object_key from product_image where product_id=? order by display_order",
                (row, index) -> new Photo(row.getObject(1, UUID.class), row.getString(2)), product);
    }

    public Result updateProduct(UUID id, String seller, long version, String description, List<Photo> photos,
                                UUID revision, String correlationId) {
        return transaction.execute(status -> {
            var entry = read(id, seller, " for no key update of a").orElse(null);
            if (entry == null) return Result.NOT_FOUND;
            Instant now = clock.instant();
            if (!entry.editableAt(now) || entry.productStatus() != ProductStatus.PUBLISHED) return Result.NOT_EDITABLE;
            if (entry.auction().version() != version || entry.catalogMedia() != (revision != null)) return Result.VERSION_MISMATCH;
            UUID product = entry.auction().productId();
            if (!entry.catalogProduct()) {
                jdbc.update("update product set description=?, version=version+1, updated_at=? where product_id=?",
                        description, Timestamp.from(now), product);
            }
            if (revision == null) {
                jdbc.update("update product_image set display_order=display_order+10 where product_id=?", product);
                for (int i = 0; i < photos.size(); i++) {
                    var photo = photos.get(i);
                    jdbc.update("""
                            insert into product_image (image_id, product_id, object_key, display_order, created_at)
                            values (?, ?, ?, ?, ?)
                            on conflict (image_id) do update set display_order=excluded.display_order
                            """, photo.id(), product, photo.objectKey(), i, Timestamp.from(now));
                }
                jdbc.update("delete from product_image where product_id=? and display_order>=10", product);
            }
            jdbc.update("update auction set catalog_product_revision=?, version=version+1, updated_at=? where auction_id=?",
                    revision, Timestamp.from(now), id);
            JdbcSearchStateOutbox.append(jdbc, id, UUID.randomUUID(), correlationId, now);
            return Result.OK;
        });
    }

    private Optional<Entry> read(UUID id, String seller, String lock) {
        return jdbc.query(SELECT + lock, (row, index) -> {
            Auction auction = new Auction(id, row.getObject("product_id", UUID.class), seller,
                    AuctionStatus.valueOf(row.getString("status")), row.getLong("starting_price"), row.getLong("current_price"),
                    row.getTimestamp("starts_at").toInstant(), row.getTimestamp("ends_at").toInstant(), row.getLong("version"));
            return new Entry(auction, row.getString("title"), new PublicAuctionProduct(row.getString("category_id"),
                    row.getString("condition_grade"), row.getString("description")), ProductStatus.valueOf(row.getString("product_status")),
                    row.getBoolean("catalog_product"), row.getBoolean("catalog_media"),
                    row.getObject("catalog_product_revision", UUID.class),
                    row.getString("outcome"));
        }, id, seller).stream().findFirst();
    }
}
