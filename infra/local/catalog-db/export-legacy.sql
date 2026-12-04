\set ON_ERROR_STOP on
begin isolation level repeatable read read only;
do $$
begin
    if current_database() <> 'bidflow' then
        raise exception 'expected the isolated Auction database';
    end if;
    if exists (
        select 1 from listing_idempotency l
        join product p on p.product_id=l.product_id
        join auction a on a.auction_id=l.auction_id
        where a.product_id<>l.product_id or l.seller_id<>p.seller_id or l.seller_id<>a.seller_id
           or p.catalog_has_thumbnail is not null
    ) then
        raise exception 'inconsistent legacy auction binding';
    end if;
end
$$;

copy (
    with products as (
        select product_id,seller_id,title,description,category_id,condition_grade,status,created_at
        from product where catalog_has_thumbnail is null
    ), photos as (
        select i.image_id,i.product_id,i.object_key,i.display_order
        from product_image i join products p using (product_id)
    ), receipts as (
        select seller_id,idempotency_key,payload_hash,auction_id as registration_id,product_id,auction_id,
               'CREATED' as state,created_at as accepted_at,1 as hash_version
        from listing_idempotency
    )
    select kind, payload from (
        select 0 as rank, 'product' as kind, to_jsonb(p) as payload from products p
        union all select 0,'image',to_jsonb(i) from photos i
        union all select 0,'receipt',to_jsonb(r) from receipts r
        union all select 1,'manifest',jsonb_build_object(
            'products',(select count(*) from products),
            'images',(select count(*) from photos),
            'receipts',(select count(*) from receipts)
        )
    ) snapshot order by rank
) to stdout with (format csv);
commit;
