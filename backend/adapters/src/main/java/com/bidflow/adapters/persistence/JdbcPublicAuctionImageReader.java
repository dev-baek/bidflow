package com.bidflow.adapters.persistence;

import com.bidflow.application.auction.PublicAuctionImageReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcPublicAuctionImageReader implements PublicAuctionImageReader {
    private static final String CATALOG_OWNED = """
            (p.catalog_has_thumbnail is not null
             or exists (select 1 from legacy_catalog_media m where m.auction_id = a.auction_id))
            """;
    private static final String PUBLIC_AUCTION_IMAGES = """
              from auction a
              join product p on a.product_id = p.product_id
         left join product_image i on p.product_id = i.product_id
             where a.auction_id = ?
               and not %s
               and p.status = 'PUBLISHED'
               and a.status in ('SCHEDULED', 'ACTIVE', 'ENDED')
            """.formatted(CATALOG_OWNED);
    private final JdbcTemplate jdbc;

    public JdbcPublicAuctionImageReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean isPublicCatalogAuction(UUID auctionId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (
                    select 1 from auction a join product p on a.product_id = p.product_id
                    where a.auction_id = ? and %s
                      and p.status = 'PUBLISHED' and a.status in ('SCHEDULED', 'ACTIVE', 'ENDED')
                )
                """.formatted(CATALOG_OWNED), Boolean.class, auctionId));
    }

    public UUID catalogRevision(UUID auctionId) {
        return jdbc.query("select catalog_product_revision from auction where auction_id=?",
                rows -> rows.next() ? rows.getObject(1, UUID.class) : null, auctionId);
    }

    @Override
    public Optional<List<UUID>> findImageIds(UUID auctionId) {
        return jdbc.query("select i.image_id " + PUBLIC_AUCTION_IMAGES + " order by i.display_order", rows -> {
            if (!rows.next()) return Optional.empty();
            var ids = new ArrayList<UUID>();
            do {
                var id = rows.getObject("image_id", UUID.class);
                if (id != null) ids.add(id);
            } while (rows.next());
            return Optional.of(List.copyOf(ids));
        }, auctionId);
    }

    @Override
    public Optional<String> findObjectKey(UUID auctionId, UUID imageId) {
        return jdbc.query("select i.object_key " + PUBLIC_AUCTION_IMAGES + " and i.image_id = ?",
                rows -> rows.next() ? Optional.of(rows.getString("object_key")) : Optional.empty(), auctionId, imageId);
    }

    @Override
    public Optional<String> findThumbnailObjectKey(UUID auctionId) {
        return jdbc.query("select i.object_key " + PUBLIC_AUCTION_IMAGES + " order by i.display_order limit 1",
                rows -> rows.next() ? Optional.ofNullable(rows.getString("object_key")) : Optional.empty(), auctionId);
    }
}
