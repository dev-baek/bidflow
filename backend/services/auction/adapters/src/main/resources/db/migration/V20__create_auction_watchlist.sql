create table auction_watchlist (
    subject varchar(128) not null,
    auction_id uuid not null references auction (auction_id) on delete cascade,
    saved_at timestamptz not null,
    primary key (subject, auction_id)
);

create index ix_auction_watchlist_subject_saved_at
    on auction_watchlist (subject, saved_at desc, auction_id desc);
