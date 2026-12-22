create table auction_trade_confirmation (
    auction_id uuid primary key references auction_result (auction_id),
    seller_confirmed_at timestamptz,
    buyer_confirmed_at timestamptz,
    completed_at timestamptz generated always as (
        case when seller_confirmed_at is not null and buyer_confirmed_at is not null
             then greatest(seller_confirmed_at, buyer_confirmed_at)
        end
    ) stored,
    check (seller_confirmed_at is not null or buyer_confirmed_at is not null)
);
