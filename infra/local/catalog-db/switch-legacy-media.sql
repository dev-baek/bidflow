\set ON_ERROR_STOP on
begin;
set local time zone 'UTC';
do $$
begin
    if current_database() <> 'bidflow' or
       (select phase from legacy_listing_write_gate where singleton for update) is distinct from 'PAUSED' then
        raise exception 'legacy media switch requires isolated Auction in PAUSED';
    end if;
end
$$;

create temp table legacy_media_proof (kind text not null, payload jsonb not null) on commit drop;
\copy legacy_media_proof from pstdin with (format csv)

lock table product, product_image, listing_idempotency, legacy_catalog_media in share row exclusive mode;
create temp table legacy_media_expected on commit drop as
select a.auction_id, jsonb_build_object(
    'receipt', to_jsonb(l),
    'product', to_jsonb(p) - array['updated_at','version','search_version','catalog_has_thumbnail'],
    'images', coalesce((
        select jsonb_agg(to_jsonb(i) - array['alt_text','created_at'] order by i.display_order)
        from product_image i where i.product_id=p.product_id
    ), '[]'::jsonb)
) as payload
from listing_idempotency l
join auction a on a.auction_id=l.auction_id and a.product_id=l.product_id and a.seller_id=l.seller_id
join product p on p.product_id=l.product_id and p.seller_id=l.seller_id
where p.catalog_has_thumbnail is null;

do $$
declare
    expected bigint := (select count(*) from legacy_media_expected);
begin
    if (select count(*) from legacy_media_proof where kind='manifest') <> 1
        or not exists (select 1 from legacy_media_proof where kind='manifest'
                       and payload=jsonb_build_object('entries',expected))
        or (select count(*) from legacy_media_proof where kind='entry') <> expected
        or (select count(*) from legacy_media_proof) <> expected+1
        or (select count(*) from listing_idempotency) <> expected
        or exists (
            select payload from legacy_media_expected
            except select payload from legacy_media_proof where kind='entry'
        )
        or exists (
            select payload from legacy_media_proof where kind='entry'
            except select payload from legacy_media_expected
        )
        or exists (
            select auction_id from legacy_catalog_media
            except select auction_id from legacy_media_expected
        ) then
        raise exception 'legacy media proof mismatch';
    end if;
end
$$;

insert into legacy_catalog_media (auction_id)
select auction_id from legacy_media_expected on conflict do nothing;
commit;
