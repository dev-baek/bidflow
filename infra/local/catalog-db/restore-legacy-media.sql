\set ON_ERROR_STOP on
begin;
do $$
begin
    if current_database() <> 'bidflow' or
       (select phase from legacy_listing_write_gate where singleton for update) is distinct from 'PAUSED' then
        raise exception 'legacy media restore requires isolated Auction in PAUSED';
    end if;
end
$$;
delete from legacy_catalog_media;
commit;
