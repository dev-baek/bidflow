\set ON_ERROR_STOP on
begin;

do $$
begin
    if current_database() <> 'bidflow' or current_user <> 'bidflow_auction_owner' then
        raise exception 'Auction runtime grants require the matching database owner';
    end if;
end
$$;

grant select, insert, update, delete on all tables in schema public to bidflow_auction_runtime;
revoke all on table public.flyway_schema_history, public.legacy_listing_write_gate, public.legacy_catalog_media
    from bidflow_auction_runtime;
grant select on table public.legacy_listing_write_gate, public.legacy_catalog_media to bidflow_auction_runtime;
commit;
