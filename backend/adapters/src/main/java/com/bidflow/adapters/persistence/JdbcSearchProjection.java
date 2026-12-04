package com.bidflow.adapters.persistence;

final class JdbcSearchProjection {
    private JdbcSearchProjection() {}

    // Keep the snapshot and live Outbox on exactly the same public projection.
    static final String SELECT = """
            select p.product_id,
                   jsonb_build_object('productId', p.product_id, 'searchVersion', p.search_version)
                   || case when p.status = 'PUBLISHED' and a.status in ('SCHEDULED','ACTIVE') then
                      jsonb_build_object(
                          'searchable', true, 'auctionId', a.auction_id, 'title', p.title, 'categoryId', p.category_id,
                          'hasThumbnail', coalesce(p.catalog_has_thumbnail, exists (select 1 from product_image where product_id = p.product_id)),
                          'currentPrice', a.current_price, 'status', a.status,
                          'startsAt', to_char(a.starts_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                          'endsAt', to_char(a.ends_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'))
                      else '{"searchable":false}'::jsonb end as payload
            from product p left join lateral (
                select auction_id, current_price, status, starts_at, ends_at
                from auction where product_id = p.product_id order by created_at desc, auction_id desc limit 1
            ) a on true
            """;
}
