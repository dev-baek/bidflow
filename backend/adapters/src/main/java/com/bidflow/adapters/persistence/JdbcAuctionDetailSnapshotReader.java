package com.bidflow.adapters.persistence;

import com.bidflow.application.auction.AuctionDetailSnapshot;
import com.bidflow.application.auction.AuctionDetailSnapshotReader;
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
                       a.current_price, a.starts_at, a.ends_at, a.status, a.version, r.outcome, r.final_price
                  from auction a
                  join product p on p.product_id = a.product_id
             left join auction_result r on r.auction_id = a.auction_id
                 where a.auction_id = ?
                """, resultSet -> resultSet.next()
                ? Optional.of(new AuctionDetailSnapshot(
                        resultSet.getObject("auction_id", UUID.class), resultSet.getString("title"),
                        resultSet.getBoolean("has_thumbnail"), resultSet.getLong("current_price"),
                        resultSet.getTimestamp("starts_at").toInstant(), resultSet.getTimestamp("ends_at").toInstant(), resultSet.getString("status"),
                        resultSet.getLong("version"), resultSet.getString("outcome"),
                        resultSet.getObject("final_price", Long.class)))
                : Optional.empty(), auctionId);
    }
}
