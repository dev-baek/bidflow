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
                select ?, 'Product', p.product_id, ?, p.product_id::text, ?, ?, 1,
                       jsonb_build_object('productId', p.product_id, 'searchVersion', p.search_version)
                       || case when p.status = 'PUBLISHED' and a.status in ('SCHEDULED','ACTIVE') then
                          jsonb_build_object(
                              'searchable', true, 'auctionId', a.auction_id, 'title', p.title, 'categoryId', p.category_id,
                              'hasThumbnail', exists (select 1 from product_image where product_id = p.product_id),
                              'currentPrice', a.current_price, 'status', a.status,
                              'startsAt', to_char(a.starts_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                              'endsAt', to_char(a.ends_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'))
                          else '{"searchable":false}'::jsonb end, ?
                from product p left join lateral (
                    select auction_id, current_price, status, starts_at, ends_at
                    from auction where product_id = p.product_id order by created_at desc, auction_id desc limit 1
                ) a on true where p.product_id = ?
                """, eventId, SearchStateEvent.TOPIC, correlationId, SearchStateEvent.TYPE, Timestamp.from(occurredAt), productId);
        if (inserted != 1) throw new IllegalStateException("search state outbox entry was not written");
    }
}
