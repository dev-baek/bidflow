alter table bid_ledger add column auction_version bigint;

-- Published acceptance events already carry the confirmed order for existing ledger rows.
update bid_ledger ledger
set auction_version = accepted.auction_version
from (
    select payload ->> 'bidRequestId' as request_id,
           (payload ->> 'auctionVersion')::bigint as auction_version
    from outbox_event
    where event_type = 'BidAccepted'
) accepted
where ledger.decision = 'ACCEPTED'
  and ledger.bid_request_id = accepted.request_id::uuid;
