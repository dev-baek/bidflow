-- Read-only gate before any schema change; historical settled trades are never rewritten.
do $$
begin
    if exists (
        select 1 from auction
        where status in ('SCHEDULED', 'ACTIVE')
          and (starting_price not between 10 and 1000000000
            or current_price not between 10 and 1000000000
            or effective_winner_maximum not between 10 and 1000000000)
    ) or exists (
        select 1 from auto_bid_maximum m join auction a using (auction_id)
        where a.status in ('SCHEDULED', 'ACTIVE') and m.maximum not between 10 and 1000000000
    ) or exists (
        select 1 from bid_request
        where status = 'RECEIVED' and amount not between 10 and 1000000000
    ) then
        raise exception 'WON_AMOUNT_RANGE_PREFLIGHT_FAILED';
    end if;
end $$;

alter table auction drop constraint ck_auction_starting_price,
    add constraint ck_auction_starting_price check (starting_price >= 10);
alter table bid_request drop constraint ck_bid_request_amount,
    add constraint ck_bid_request_amount check (amount >= 10);
alter table auto_bid_maximum drop constraint ck_auto_bid_maximum_value,
    add constraint ck_auto_bid_maximum_value check (maximum >= 10);
alter table auction_result drop constraint ck_auction_result_values,
    add constraint ck_auction_result_values check (
        (outcome = 'SOLD' and winner_id is not null and final_price is not null and final_price >= 10)
        or (outcome = 'UNSOLD' and winner_id is null and final_price is null)
    );
alter table bid_ledger drop constraint ck_bid_ledger_requested_amount,
    drop constraint ck_bid_ledger_accepted_values,
    add constraint ck_bid_ledger_requested_amount check (requested_amount >= 10),
    add constraint ck_bid_ledger_accepted_values check (
        (decision = 'ACCEPTED' and current_price is not null and current_price >= 10 and rejection_reason is null)
        or (decision = 'REJECTED' and current_price is null and rejection_reason is not null)
    );
