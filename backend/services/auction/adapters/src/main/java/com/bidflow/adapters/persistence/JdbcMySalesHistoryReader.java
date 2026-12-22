package com.bidflow.adapters.persistence;

import com.bidflow.application.auction.AuctionHistoryPosition;
import com.bidflow.application.auction.AuctionListingHistory;
import com.bidflow.application.auction.MySalesHistoryReader;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcMySalesHistoryReader implements MySalesHistoryReader {
    private final JdbcAuctionListingHistory history;

    public JdbcMySalesHistoryReader(JdbcTemplate jdbc) {
        this.history = new JdbcAuctionListingHistory(jdbc, JdbcAuctionListingHistory.Scope.SELLER);
    }

    @Override
    public List<AuctionListingHistory> find(String sellerId, AuctionListingHistory.State state,
                                             AuctionHistoryPosition after, Instant now, int limit) {
        return history.find(sellerId, state, after, now, limit);
    }
}
