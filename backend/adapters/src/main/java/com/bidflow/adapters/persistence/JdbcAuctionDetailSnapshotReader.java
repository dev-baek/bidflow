package com.bidflow.adapters.persistence;

import com.bidflow.application.auction.AuctionDetailSnapshot;
import com.bidflow.application.auction.AuctionDetailSnapshotReader;
import com.bidflow.application.auction.PublicAuctionProduct;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Reads only the public auction projection from the PostgreSQL source of truth. */
public final class JdbcAuctionDetailSnapshotReader implements AuctionDetailSnapshotReader {
    private final JdbcTemplate jdbc;

    public JdbcAuctionDetailSnapshotReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<AuctionDetailSnapshot> findByAuctionId(UUID auctionId) {
        return jdbc.query("""
                select a.auction_id, p.title,
                       (p.status = 'PUBLISHED' and a.status <> 'CANCELLED'
                        and coalesce(p.catalog_has_thumbnail, exists (select 1 from product_image i where i.product_id = p.product_id))) as has_thumbnail,
                       a.current_price, a.starts_at, a.ends_at, a.status, a.version, r.outcome, r.final_price,
                       a.starting_price,
                       (select count(*) from bid_ledger l where l.auction_id = a.auction_id and l.decision = 'ACCEPTED') as accepted_bid_count,
                       p.status = 'PUBLISHED' and a.status <> 'CANCELLED' as public_product,
                       (p.catalog_has_thumbnail is not null or a.catalog_product_revision is not null) as catalog_product,
                       p.category_id, p.condition_grade, p.description
                  from auction a
                  join product p on p.product_id = a.product_id
             left join auction_result r on r.auction_id = a.auction_id
                 where a.auction_id = ?
                """, rows -> {
                    if (!rows.next()) return Optional.empty();
                    boolean published = rows.getBoolean("public_product");
                    var product = published ? new PublicAuctionProduct(rows.getString("category_id"),
                            rows.getString("condition_grade"), rows.getString("description")) : null;
                    return Optional.of(new AuctionDetailSnapshot(
                            rows.getObject("auction_id", UUID.class), rows.getString("title"),
                            rows.getBoolean("has_thumbnail"), rows.getLong("current_price"),
                            rows.getTimestamp("starts_at").toInstant(), rows.getTimestamp("ends_at").toInstant(),
                            rows.getString("status"), rows.getLong("version"),
                            rows.getString("outcome"), rows.getObject("final_price", Long.class),
                            rows.getLong("starting_price"), rows.getLong("accepted_bid_count"),
                            product, published && rows.getBoolean("catalog_product")));
                }, auctionId);
    }
}
