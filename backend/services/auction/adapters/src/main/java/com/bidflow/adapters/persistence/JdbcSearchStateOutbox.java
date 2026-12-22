package com.bidflow.adapters.persistence;

import com.bidflow.event.SearchStateEvent;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Appends the public search projection inside the transaction that changed its source. */
final class JdbcSearchStateOutbox {
    private JdbcSearchStateOutbox() {}

    static void append(JdbcTemplate jdbc, UUID auctionId, UUID eventId, String correlationId, Instant occurredAt) {
        UUID productId = jdbc.queryForObject("""
                update product set search_version = search_version + 1
                where product_id = (select product_id from auction where auction_id = ?)
                returning product_id
                """, UUID.class, auctionId);

        // Read the projection after acquiring the product revision lock.
        int inserted = jdbc.update("""
                insert into outbox_event (event_id,aggregate_type,aggregate_id,topic,partition_key,
                                          correlation_id,event_type,schema_version,payload,occurred_at)
                select ?, 'Product', projection.product_id, ?, projection.product_id::text, ?, ?, 1, projection.payload, ?
                from (
                """ + JdbcSearchProjection.SELECT + "where p.product_id = ?) projection",
                eventId, SearchStateEvent.TOPIC, correlationId, SearchStateEvent.TYPE, Timestamp.from(occurredAt), productId);
        if (inserted != 1) throw new IllegalStateException("search state outbox entry was not written");
    }
}
