create table member_account (
    subject varchar(128) primary key,
    nickname varchar(30),
    status varchar(16) not null default 'ACTIVE',
    version bigint not null default 1 check (version >= 1),
    created_at timestamptz not null,
    updated_at timestamptz not null,
    withdrawn_at timestamptz,
    withdrawal_next_attempt_at timestamptz,
    constraint ck_member_account_lifecycle check (
        (status = 'ACTIVE' and nickname is not null and char_length(nickname) between 2 and 30
            and withdrawn_at is null and withdrawal_next_attempt_at is null)
        or (status = 'WITHDRAWING' and nickname is not null and withdrawn_at is null
            and withdrawal_next_attempt_at is not null)
        or (status = 'WITHDRAWN' and nickname is null and withdrawn_at is not null
            and withdrawal_next_attempt_at is null)
    )
);

create index ix_member_account_withdrawal_due on member_account (withdrawal_next_attempt_at)
    where status = 'WITHDRAWING';

create index ix_bid_request_member_pending on bid_request (bidder_id) where status = 'RECEIVED';
create index ix_bid_ledger_member_accepted on bid_ledger (bidder_id, auction_id) where decision = 'ACCEPTED';
