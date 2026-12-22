alter table public.legacy_listing_write_gate
    add column catalog_writes_enabled boolean not null default false,
    add constraint ck_catalog_writes_require_retirement
        check (not catalog_writes_enabled or phase = 'RETIRED');
