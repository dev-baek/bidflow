\set ON_ERROR_STOP on

-- One read-only snapshot, with no row identifiers or event payloads.
select json_build_object(
    'database', current_database(),
    'phase', (select phase from public.legacy_listing_write_gate where singleton),
    'pendingOutbox', count(*),
    'pendingLegacyListing', count(*) filter (where topic = 'listing-event')
)
from public.outbox_event
where published_at is null;
