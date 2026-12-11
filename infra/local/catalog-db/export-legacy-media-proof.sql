\set ON_ERROR_STOP on
begin isolation level repeatable read read only;
set local time zone 'UTC';
do $$
begin
    if current_database() <> 'bidflow_catalog'
        or exists (select 1 from catalog_creation_outbox)
        or exists (select 1 from catalog_registration
            where hash_version <> 1 or state <> 'CREATED' or registration_id <> auction_id) then
        raise exception 'legacy media proof requires an isolated staged Catalog database without native writes';
    end if;
end
$$;

copy (
    with entries as (
        select jsonb_build_object(
            'receipt', to_jsonb(r),
            'product', to_jsonb(p),
            'images', coalesce((
                select jsonb_agg(to_jsonb(i) - 'thumbnail_object_key' order by i.display_order)
                from catalog_product_image i where i.product_id=p.product_id
            ), '[]'::jsonb)
        ) as payload
        from (
            select seller_id,idempotency_key,payload_hash,product_id,auction_id,accepted_at as created_at
            from catalog_registration
        ) r join catalog_product p using (product_id)
    )
    select kind,payload from (
        select 0 as rank,'entry' as kind,payload from entries
        union all select 1,'manifest',jsonb_build_object('entries',(select count(*) from entries))
    ) proof order by rank
) to stdout with (format csv);
commit;
