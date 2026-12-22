create table public.legacy_listing_write_gate (
    singleton boolean primary key default true check (singleton),
    phase text not null check (phase in ('LEGACY', 'PAUSED', 'RETIRED'))
);

insert into public.legacy_listing_write_gate (phase) values ('LEGACY');

create function public.validate_legacy_listing_phase() returns trigger
language plpgsql set search_path = pg_catalog as $$
begin
    if new.phase = old.phase
        or (old.phase = 'LEGACY' and new.phase = 'PAUSED')
        or (old.phase = 'PAUSED' and new.phase in ('LEGACY','RETIRED')) then
        return new;
    end if;
    raise exception using errcode = '23514', message = 'invalid legacy registration phase transition';
end
$$;

create trigger validate_legacy_listing_phase before update on public.legacy_listing_write_gate
for each row execute function public.validate_legacy_listing_phase();

-- Lock the gate through commit, including for old Auction binaries with no application-level check.
create function public.require_legacy_listing_writes_enabled() returns trigger
language plpgsql security definer set search_path = pg_catalog as $$
declare
    write_phase text;
begin
    select phase into write_phase
    from public.legacy_listing_write_gate where singleton for share;
    if write_phase is distinct from 'LEGACY' then
        raise exception using errcode = 'BF001', message = 'legacy registration unavailable';
    end if;
    return new;
end
$$;

revoke all on function public.require_legacy_listing_writes_enabled() from public;

create trigger fence_new_legacy_registrations before insert on public.listing_idempotency
for each row execute function public.require_legacy_listing_writes_enabled();
