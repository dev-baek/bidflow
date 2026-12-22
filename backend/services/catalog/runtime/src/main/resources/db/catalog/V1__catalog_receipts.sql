create table catalog_product (
    product_id uuid primary key,
    seller_id varchar(128) not null,
    title varchar(100) not null,
    description varchar(5000) not null,
    category_id varchar(64) not null,
    condition_grade varchar(16) not null check (condition_grade in ('NEW','LIKE_NEW','GOOD','FAIR','POOR')),
    status varchar(16) not null check (status in ('PUBLISHED','UNPUBLISHED')),
    created_at timestamptz not null
);

create table catalog_product_image (
    image_id uuid primary key,
    product_id uuid not null references catalog_product(product_id),
    object_key varchar(1024) not null,
    display_order integer not null check (display_order >= 0),
    unique (product_id, display_order)
);

create table catalog_registration (
    seller_id varchar(128) not null,
    idempotency_key varchar(128) not null,
    payload_hash char(64) not null,
    registration_id uuid not null unique,
    product_id uuid not null references catalog_product(product_id) deferrable initially deferred,
    auction_id uuid not null unique,
    state varchar(16) not null check (state in ('PENDING','CREATED','REJECTED')),
    reason_code varchar(64),
    accepted_at timestamptz not null,
    primary key (seller_id, idempotency_key),
    check ((state = 'REJECTED') = (reason_code is not null))
);

create table catalog_creation_outbox (
    event_id uuid primary key,
    registration_id uuid not null unique references catalog_registration(registration_id),
    topic varchar(64) not null,
    partition_key varchar(64) not null,
    event_type varchar(64) not null,
    schema_version integer not null,
    correlation_id varchar(64) not null,
    payload jsonb not null,
    occurred_at timestamptz not null,
    published_at timestamptz
);

create index ix_catalog_creation_outbox_pending on catalog_creation_outbox(occurred_at, event_id) where published_at is null;
