alter table product
    add column search_version bigint not null default 0
    check (search_version >= 0);

alter table outbox_event drop constraint ck_outbox_topic,
    add constraint ck_outbox_topic check (topic in ('listing-event', 'bid-command', 'bid-event', 'search-state-event'));
