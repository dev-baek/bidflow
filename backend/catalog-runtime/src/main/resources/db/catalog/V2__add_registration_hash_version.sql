alter table catalog_registration
    add column hash_version smallint not null default 2 check (hash_version in (1, 2)),
    add constraint ck_catalog_legacy_receipt_created check (hash_version <> 1 or state = 'CREATED');
