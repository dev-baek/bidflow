-- Catalog-backed rows here are Auction's local read projection, not Catalog product records.
alter table product
    add column catalog_has_thumbnail boolean,
    alter column description drop not null,
    alter column condition_grade drop not null,
    add constraint ck_product_local_or_catalog_shape check (
        (catalog_has_thumbnail is null and description is not null and condition_grade is not null)
        or (catalog_has_thumbnail is not null and description is null and condition_grade is null)
    );

create table auction_creation_decision (
    registration_id uuid primary key,
    product_id uuid not null unique,
    auction_id uuid not null unique,
    request_data jsonb not null check (jsonb_typeof(request_data) = 'object'),
    reason_code varchar(32) check (reason_code in ('INVALID_SCHEDULE', 'START_TIME_PASSED')),
    result_event_id uuid not null unique,
    decided_at timestamptz not null,
    created_auction_id uuid generated always as (case when reason_code is null then auction_id end) stored
        references auction(auction_id) deferrable initially deferred
);

alter table outbox_event drop constraint ck_outbox_topic,
    add constraint ck_outbox_topic check (topic in ('listing-event', 'bid-command', 'bid-event', 'search-state-event', 'auction-creation-result'));
