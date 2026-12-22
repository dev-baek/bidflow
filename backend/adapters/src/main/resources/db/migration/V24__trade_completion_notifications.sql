alter table auction_notification drop constraint auction_notification_kind_check;
alter table auction_notification add constraint auction_notification_kind_check
    check (kind in ('OUTBID','EXTENDED','WON','LOST','SOLD','UNSOLD','WATCH_SOLD','WATCH_UNSOLD','TRADE_COMPLETED'));

create index ix_auction_result_winner_trades on auction_result (winner_id, determined_at desc, auction_id desc)
    where outcome = 'SOLD';
