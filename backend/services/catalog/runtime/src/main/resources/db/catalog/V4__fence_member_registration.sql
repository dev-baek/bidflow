create table catalog_member_registration_gate (
    seller_id varchar(128) primary key,
    withdrawal_version bigint not null default 0 check (withdrawal_version >= 0),
    frozen boolean not null default false,
    check (withdrawal_version > 0 or not frozen)
);

create index ix_catalog_registration_pending_seller
    on catalog_registration (seller_id) where state = 'PENDING';
