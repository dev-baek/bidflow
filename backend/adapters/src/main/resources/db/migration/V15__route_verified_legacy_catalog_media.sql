create table legacy_catalog_media (
    auction_id uuid primary key references auction (auction_id)
);
