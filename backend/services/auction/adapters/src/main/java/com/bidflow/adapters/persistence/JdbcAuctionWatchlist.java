package com.bidflow.adapters.persistence;

import com.bidflow.application.auction.AuctionHistoryPosition;
import com.bidflow.application.auction.AuctionListingHistory;
import com.bidflow.application.auction.AuctionWatchlist;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

public final class JdbcAuctionWatchlist implements AuctionWatchlist {
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final JdbcAuctionListingHistory history;

    public JdbcAuctionWatchlist(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.history = new JdbcAuctionListingHistory(jdbc, JdbcAuctionListingHistory.Scope.WATCHLIST);
    }

    @Override
    public List<AuctionListingHistory> find(String subject, AuctionListingHistory.State state,
                                           AuctionHistoryPosition after, Instant now, int limit) {
        return history.find(subject, state, after, now, limit);
    }

    @Override
    public Set<UUID> savedAmong(String subject, List<UUID> ids) {
        if (ids.isEmpty()) return Set.of();
        return Set.copyOf(named.query("""
                select auction_id from auction_watchlist
                where subject = :subject and auction_id in (:ids)
                """, Map.of("subject", subject, "ids", ids), (row, index) -> row.getObject("auction_id", UUID.class)));
    }

    @Override
    public boolean save(String subject, UUID auctionId, Instant now) {
        int inserted = jdbc.update("""
                insert into auction_watchlist (subject, auction_id, saved_at)
                select ?, a.auction_id, ?
                from auction a join product p on p.product_id = a.product_id
                where a.auction_id = ? and p.status = 'PUBLISHED' and a.status <> 'CANCELLED'
                on conflict (subject, auction_id) do update set saved_at = auction_watchlist.saved_at
                """, subject, Timestamp.from(now), auctionId);
        return inserted > 0 || savedAmong(subject, List.of(auctionId)).contains(auctionId);
    }

    @Override
    public void remove(String subject, UUID auctionId) {
        jdbc.update("delete from auction_watchlist where subject = ? and auction_id = ?", subject, auctionId);
    }
}
