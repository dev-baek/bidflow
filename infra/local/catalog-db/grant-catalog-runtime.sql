\set ON_ERROR_STOP on
begin;

do $$
begin
    if current_database() <> 'bidflow_catalog' or current_user <> 'bidflow_catalog_owner' then
        raise exception 'Catalog runtime grants require the matching database owner';
    end if;
end
$$;

grant select, insert, update, delete on all tables in schema public to bidflow_catalog_runtime;
revoke all on table public.flyway_schema_history from bidflow_catalog_runtime;
commit;
