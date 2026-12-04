\set ON_ERROR_STOP on

-- Run after the respective owner has applied Flyway; repeat after adding tables.
\connect bidflow
begin;
grant select, insert, update, delete on all tables in schema public to bidflow_auction_runtime;
revoke all on table public.flyway_schema_history from bidflow_auction_runtime;
revoke insert, update, delete on table public.legacy_listing_write_gate from bidflow_auction_runtime;
revoke insert, update, delete on table public.legacy_catalog_media from bidflow_auction_runtime;
commit;

\connect bidflow_catalog
begin;
grant select, insert, update, delete on all tables in schema public to bidflow_catalog_runtime;
revoke all on table public.flyway_schema_history from bidflow_catalog_runtime;
commit;
