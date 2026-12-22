package com.bidflow.adapters.persistence;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcAuctionNotifications {
    private final JdbcTemplate jdbc;

    public JdbcAuctionNotifications(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void outbid(UUID event, UUID auction, Instant at, String subject) {
        jdbc.update("""
                insert into auction_notification (subject, source_event_id, auction_id, kind, occurred_at)
                values (?, ?, ?, 'OUTBID', ?) on conflict (subject, source_event_id, kind) do nothing
                """, subject, event, auction, Timestamp.from(at));
    }

    public void extended(UUID event, UUID auction, Instant at, Instant endsAt) {
        jdbc.update("""
                insert into auction_notification (subject, source_event_id, auction_id, kind, occurred_at, extended_ends_at)
                select subject, ?, auction_id, 'EXTENDED', ?, ? from auction_watchlist
                where auction_id=? and saved_at<=?
                on conflict (subject, source_event_id, kind) do nothing
                """, event, Timestamp.from(at), Timestamp.from(endsAt), auction, Timestamp.from(at));
    }

    public void ended(UUID event, UUID auction, Instant at) {
        jdbc.update("""
                with result as (
                    select a.auction_id, a.seller_id, r.winner_id, r.outcome
                    from auction a join auction_result r using (auction_id) where a.auction_id=?
                ), participants as (
                    select distinct l.bidder_id as subject from bid_ledger l join result using (auction_id)
                    where l.decision='ACCEPTED'
                    union select winner_id from result where winner_id is not null
                ), recipients as (
                    select seller_id as subject, outcome as kind from result
                    union all
                    select subject, case when outcome='UNSOLD' then 'UNSOLD' when subject=winner_id then 'WON' else 'LOST' end
                    from participants cross join result where subject<>seller_id
                    union all
                    select w.subject, 'WATCH_' || r.outcome from auction_watchlist w join result r using (auction_id)
                    where w.saved_at<=? and w.subject<>r.seller_id
                        and not exists (select 1 from participants p where p.subject=w.subject)
                )
                insert into auction_notification (subject, source_event_id, auction_id, kind, occurred_at)
                select subject, ?, auction_id, kind, ? from recipients cross join result
                on conflict (subject, source_event_id, kind) do nothing
                """, auction, Timestamp.from(at), event, Timestamp.from(at));
    }

    public record Entry(UUID id, UUID auctionId, String title, String kind, Instant occurredAt, Instant endsAt, Instant readAt) {}

    public List<Entry> find(String subject, Instant before, UUID id, int limit) {
        Timestamp cursor = before == null ? null : Timestamp.from(before);
        return jdbc.query("""
                select n.notification_id, n.auction_id, p.title, n.kind, n.occurred_at, n.extended_ends_at, n.read_at
                from auction_notification n join auction a using (auction_id) join product p on p.product_id=a.product_id
                where n.subject=? and (cast(? as timestamptz) is null or (n.occurred_at, n.notification_id)<(?,?))
                order by n.occurred_at desc, n.notification_id desc limit ?
                """, (row, i) -> new Entry(row.getObject(1, UUID.class), row.getObject(2, UUID.class), row.getString(3),
                row.getString(4), row.getTimestamp(5).toInstant(), instant(row.getTimestamp(6)), instant(row.getTimestamp(7))),
                subject, cursor, cursor, id, limit);
    }

    public boolean hasUnread(String subject) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists(select 1 from auction_notification where subject=? and read_at is null)
                """, Boolean.class, subject));
    }

    public boolean markRead(String subject, UUID id, Instant at) {
        return jdbc.update("""
                update auction_notification set read_at=coalesce(read_at, ?)
                where subject=? and notification_id=?
                """, Timestamp.from(at), subject, id) == 1;
    }

    private static Instant instant(Timestamp time) {
        return time == null ? null : time.toInstant();
    }
}
