create table auction_notification (
    notification_id uuid primary key default gen_random_uuid(),
    subject varchar(128) not null,
    source_event_id uuid not null,
    auction_id uuid not null references auction (auction_id) on delete cascade,
    kind varchar(24) not null check (kind in ('OUTBID','EXTENDED','WON','LOST','SOLD','UNSOLD','WATCH_SOLD','WATCH_UNSOLD')),
    occurred_at timestamptz not null,
    extended_ends_at timestamptz,
    read_at timestamptz,
    unique (subject, source_event_id, kind),
    check ((kind = 'EXTENDED') = (extended_ends_at is not null))
);

create index ix_auction_notification_inbox
    on auction_notification (subject, occurred_at desc, notification_id desc);
create index ix_auction_notification_unread
    on auction_notification (subject) where read_at is null;
create index ix_auction_watchlist_notification
    on auction_watchlist (auction_id, saved_at);
