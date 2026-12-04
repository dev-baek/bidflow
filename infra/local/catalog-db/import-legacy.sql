\set ON_ERROR_STOP on
begin;
do $$
begin
    if current_database() <> 'bidflow_catalog' then
        raise exception 'expected the isolated Catalog database';
    end if;
end
$$;

create temp table catalog_snapshot (kind text not null, payload jsonb not null) on commit drop;
\copy catalog_snapshot from pstdin with (format csv)

create temp view incoming_product as
    select p.* from catalog_snapshot s cross join lateral jsonb_populate_record(null::catalog_product,s.payload) p
    where s.kind='product';
create temp view incoming_image as
    select i.* from catalog_snapshot s cross join lateral jsonb_populate_record(null::catalog_product_image,s.payload) i
    where s.kind='image';
create temp view incoming_receipt as
    select r.* from catalog_snapshot s cross join lateral jsonb_populate_record(null::catalog_registration,s.payload) r
    where s.kind='receipt';

lock table catalog_product, catalog_product_image, catalog_registration, catalog_creation_outbox
    in share row exclusive mode;
do $$
declare
    products bigint := (select count(*) from incoming_product);
    images bigint := (select count(*) from incoming_image);
    receipts bigint := (select count(*) from incoming_receipt);
    existing bigint := (select count(*) from catalog_product)
                     + (select count(*) from catalog_product_image)
                     + (select count(*) from catalog_registration);
begin
    if (select count(*) from catalog_snapshot where kind='manifest') <> 1
        or not exists (
            select 1 from catalog_snapshot where kind='manifest'
              and payload=jsonb_build_object('products',products,'images',images,'receipts',receipts)
        )
        or (select count(*) from catalog_snapshot) <> products+images+receipts+1 then
        raise exception 'incomplete Catalog snapshot';
    end if;
    if exists (select 1 from catalog_creation_outbox)
        or exists (select 1 from catalog_registration where hash_version<>1)
        or exists (
            select 1 from incoming_receipt
            where hash_version is distinct from 1 or state is distinct from 'CREATED'
               or registration_id is distinct from auction_id
        ) then
        raise exception 'Catalog snapshot requires legacy registrations only';
    end if;
    if existing <> 0 and existing <> products+images+receipts then
        raise exception 'Catalog snapshot mismatch';
    end if;

    insert into catalog_product select * from incoming_product on conflict (product_id) do nothing;
    insert into catalog_product_image select * from incoming_image on conflict (image_id) do nothing;
    insert into catalog_registration select * from incoming_receipt on conflict (seller_id,idempotency_key) do nothing;

    if (select count(*) from catalog_product) <> products
        or (select count(*) from catalog_product_image) <> images
        or (select count(*) from catalog_registration) <> receipts
        or exists (table incoming_product except table catalog_product)
        or exists (table incoming_image except table catalog_product_image)
        or exists (table incoming_receipt except table catalog_registration) then
        raise exception 'Catalog snapshot mismatch';
    end if;
end
$$;
drop view incoming_product, incoming_image, incoming_receipt;
commit;
