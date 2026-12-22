package com.bidflow.adapters.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bidflow.application.auction.AuctionListingHistory;
import com.bidflow.application.auction.AuctionListingHistory.State;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class JdbcAuctionListingHistoryIntegrationTest {
    private static final Instant NOW = Instant.parse("2030-01-01T12:00:00Z");

    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17.5-alpine");
    private static JdbcTemplate jdbc;
    private static JdbcMySalesHistoryReader history;

    @BeforeAll
    static void setup() {
        var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        history = new JdbcMySalesHistoryReader(jdbc);
    }

    @Test
    void usesServerTimeAndOnlyReturnsTheOwnersAuctions() {
        UUID auction = listing("time-seller", "SCHEDULED", NOW, NOW.plusSeconds(600));
        listing("other-seller", "ACTIVE", NOW.minusSeconds(5), NOW.plusSeconds(600));

        assertThat(history.find("time-seller", State.SCHEDULED, null, NOW.minusMillis(1), 20))
                .singleElement().satisfies(item -> {
                    assertThat(item.position().auctionId()).isEqualTo(auction);
                    assertThat(item.hasThumbnail()).isTrue();
                    assertThat(item.currentPrice()).isEqualTo(17_000);
                    assertThat(item.finalPrice()).isNull();
                });
        assertThat(history.find("time-seller", State.ACTIVE, null, NOW, 20)).hasSize(1);
        assertThat(history.find("time-seller", State.FINALIZING, null, NOW.plusSeconds(600), 20)).hasSize(1);
        assertThat(history.find("time-seller", State.SOLD, null, NOW.plusSeconds(600), 20)).isEmpty();

        jdbc.update("update auction set ends_at=? where auction_id=?", Timestamp.from(NOW.plusSeconds(900)), auction);
        assertThat(history.find("time-seller", State.ACTIVE, null, NOW.plusSeconds(600), 20))
                .singleElement().extracting(AuctionListingHistory::endsAt).isEqualTo(NOW.plusSeconds(900));
        assertThat(history.find("other-seller", null, null, NOW, 20))
                .singleElement().satisfies(item -> assertThat(item.position().auctionId()).isNotEqualTo(auction));
        assertThat(history.find("unrelated", null, null, NOW, 20)).isEmpty();
    }

    @Test
    void distinguishesFinalOutcomesAndPaginatesAcrossEqualCreationTimes() {
        UUID sold = listing("result-seller", "ENDED", NOW.minusSeconds(600), NOW);
        UUID unsold = listing("result-seller", "ENDED", NOW.minusSeconds(600), NOW);
        UUID cancelled = listing("result-seller", "CANCELLED", NOW, NOW.plusSeconds(600));
        jdbc.update("""
                insert into auction_result (auction_id, outcome, winner_id, final_price, determined_at)
                values (?, 'SOLD', 'buyer', 18000, ?), (?, 'UNSOLD', null, null, ?)
                """, sold, Timestamp.from(NOW), unsold, Timestamp.from(NOW));

        assertThat(history.find("result-seller", State.SOLD, null, NOW, 20))
                .singleElement().extracting(AuctionListingHistory::finalPrice).isEqualTo(18_000L);
        assertThat(history.find("result-seller", State.CANCELLED, null, NOW, 20))
                .singleElement().satisfies(item -> {
                    assertThat(item.position().auctionId()).isEqualTo(cancelled);
                    assertThat(item.hasThumbnail()).isFalse();
                });

        var first = history.find("result-seller", null, null, NOW, 1).getFirst();
        var next = history.find("result-seller", null, first.position(), NOW, 1).getFirst();
        var last = history.find("result-seller", null, next.position(), NOW, 1).getFirst();
        assertThat(List.of(first, next, last)).extracting(AuctionListingHistory::state)
                .containsExactlyInAnyOrder(State.SOLD, State.UNSOLD, State.CANCELLED);
        assertThat(history.find("result-seller", null, last.position(), NOW, 1)).isEmpty();
    }

    @Test
    void rejectsEndedAuctionWithoutAResult() {
        listing("incomplete-seller", "ENDED", NOW.minusSeconds(600), NOW);
        assertThatThrownBy(() -> history.find("incomplete-seller", null, null, NOW, 20))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void bookmarksAreScopedToTheAccountAndPreservedWhenAnAuctionEnds() {
        var watchlist = new JdbcAuctionWatchlist(jdbc);
        UUID active = listing("watch-seller", "ACTIVE", NOW.minusSeconds(30), NOW.plusSeconds(600));
        UUID ended = listing("watch-seller", "ENDED", NOW.minusSeconds(600), NOW);
        UUID cancelled = listing("watch-seller", "CANCELLED", NOW, NOW.plusSeconds(600));
        jdbc.update("""
                insert into auction_result (auction_id, outcome, winner_id, final_price, determined_at)
                values (?, 'SOLD', 'winner', 17000, ?)
                """, ended, Timestamp.from(NOW));

        assertThat(watchlist.save("watcher-a", ended, NOW)).isTrue();
        assertThat(watchlist.save("watcher-a", active, NOW.plusSeconds(2))).isTrue();
        assertThat(watchlist.save("watcher-a", ended, NOW.plusSeconds(3))).isTrue();
        assertThat(watchlist.save("watcher-a", cancelled, NOW)).isFalse();
        assertThat(watchlist.save("watcher-a", UUID.randomUUID(), NOW)).isFalse();
        assertThat(watchlist.save("watcher-b", active, NOW)).isTrue();
        assertThat(watchlist.savedAmong("watcher-b", List.of(active, ended))).containsExactly(active);

        var first = watchlist.find("watcher-a", null, null, NOW, 1).getFirst();
        assertThat(first.position().auctionId()).isEqualTo(active);
        var next = watchlist.find("watcher-a", null, first.position(), NOW, 1).getFirst();
        assertThat(next.position().auctionId()).isEqualTo(ended);
        assertThat(next.position().createdAt()).isEqualTo(NOW);
        assertThat(next.state()).isEqualTo(State.SOLD);
        assertThat(next.finalPrice()).isEqualTo(17_000L);
        assertThat(watchlist.find("watcher-a", State.SOLD, null, NOW, 20)).containsExactly(next);

        watchlist.remove("watcher-a", active);
        watchlist.remove("watcher-a", active);
        assertThat(watchlist.savedAmong("watcher-a", List.of(active, ended))).containsExactly(ended);
        assertThat(watchlist.savedAmong("watcher-b", List.of(active, ended))).containsExactly(active);
    }

    @Test
    void deduplicatesNotificationReplayAndPaginatesEqualTimesWithoutSharingReadStatus() {
        var notices = new JdbcAuctionNotifications(jdbc);
        var watchlist = new JdbcAuctionWatchlist(jdbc);
        UUID auction = listing("notification-seller", "ENDED", NOW.minusSeconds(600), NOW);
        UUID outbid = UUID.randomUUID(), extension = UUID.randomUUID(), closing = UUID.randomUUID();
        assertThat(watchlist.save("watch-notified", auction, NOW.minusSeconds(1))).isTrue();
        assertThat(watchlist.save("late-watcher", auction, NOW.plusSeconds(1))).isTrue();
        jdbc.update("insert into auction_result values (?, 'UNSOLD', null, null, ?)", auction, Timestamp.from(NOW));

        for (int replay = 0; replay < 2; replay++) {
            notices.outbid(outbid, auction, NOW, "watch-notified");
            notices.extended(extension, auction, NOW, NOW.plusSeconds(300));
            notices.ended(closing, auction, NOW);
        }
        assertThat(notices.find("watch-notified", null, null, 20))
                .extracting(JdbcAuctionNotifications.Entry::kind).containsExactlyInAnyOrder("OUTBID", "EXTENDED", "WATCH_UNSOLD");
        assertThat(notices.find("notification-seller", null, null, 20))
                .extracting(JdbcAuctionNotifications.Entry::kind).containsExactly("UNSOLD");
        assertThat(notices.find("late-watcher", null, null, 20)).isEmpty();
        var first = notices.find("watch-notified", null, null, 1).getFirst();
        assertThat(notices.find("watch-notified", first.occurredAt(), first.id(), 20))
                .hasSize(2).noneMatch(item -> item.id().equals(first.id()));
        assertThat(notices.markRead("late-watcher", first.id(), NOW)).isFalse();
        assertThat(notices.markRead("watch-notified", first.id(), NOW)).isTrue();
        assertThat(notices.markRead("watch-notified", first.id(), NOW.plusSeconds(20))).isTrue();
        assertThat(notices.find("watch-notified", null, null, 1).getFirst().readAt()).isEqualTo(NOW);
        assertThat(notices.hasUnread("watch-notified")).isTrue();
    }

    @Test
    void simultaneousSellerAndBuyerConfirmationCompletesTheSameTradeOnce() throws Exception {
        UUID auction = listing("trade-seller", "ENDED", NOW.minusSeconds(600), NOW);
        jdbc.update("""
                insert into auction_result values (?, 'SOLD', 'trade-buyer', 17200, ?)
                """, auction, Timestamp.from(NOW));
        var trades = new JdbcAuctionTrades(jdbc);
        assertThat(trades.find(auction, "visitor")).isEmpty();
        assertThat(trades.confirm(auction, "visitor", NOW)).isFalse();
        assertThat(trades.find(auction, "trade-buyer")).get().extracting(JdbcAuctionTrades.Trade::status)
                .isEqualTo(JdbcAuctionTrades.Status.AWAITING_BOTH);
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var seller = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return trades.confirm(auction, "trade-seller", NOW.plusSeconds(1));
            });
            var buyer = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return trades.confirm(auction, "trade-buyer", NOW.plusSeconds(2));
            });
            assertThat(seller.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(buyer.get(5, TimeUnit.SECONDS)).isTrue();
        }
        var completed = trades.find(auction, "trade-seller").orElseThrow();
        assertThat(completed.status()).isEqualTo(JdbcAuctionTrades.Status.COMPLETED);
        assertThat(completed.finalPrice()).isEqualTo(17200);
        assertThat(completed.sellerConfirmedAt()).isEqualTo(NOW.plusSeconds(1));
        assertThat(completed.buyerConfirmedAt()).isEqualTo(NOW.plusSeconds(2));
        assertThat(completed.completedAt()).isEqualTo(NOW.plusSeconds(2));
        assertThat(trades.confirm(auction, "trade-seller", NOW.plusSeconds(20))).isTrue();
        assertThat(trades.find(auction, "trade-seller")).contains(completed);
        var notices = new JdbcAuctionNotifications(jdbc);
        for (String participant : List.of("trade-seller", "trade-buyer")) {
            assertThat(notices.find(participant, null, null, 20)).singleElement().satisfies(notice -> {
                assertThat(notice.auctionId()).isEqualTo(auction);
                assertThat(notice.kind()).isEqualTo("TRADE_COMPLETED");
                assertThat(notice.occurredAt()).isEqualTo(completed.completedAt());
            });
        }
        assertThat(notices.find("visitor", null, null, 20)).isEmpty();

    }

    @Test
    void listsTradesByRoleAndStateAcrossEqualSaleTimesIncludingOldUnconfirmedSales() {
        UUID pending = listing("history-member", "ENDED", NOW.minusSeconds(600), NOW);
        UUID completed = listing("other-merchant", "ENDED", NOW.minusSeconds(600), NOW);
        UUID unknown = listing("other-merchant", "ENDED", NOW.minusSeconds(600), NOW);
        jdbc.update("""
                insert into auction_result values
                (?, 'SOLD', 'future-buyer', 17000, ?), (?, 'SOLD', 'history-member', 17200, ?),
                (?, 'UNSOLD', null, null, ?)
                """, pending, Timestamp.from(NOW), completed, Timestamp.from(NOW), unknown, Timestamp.from(NOW));
        var trades = new JdbcAuctionTrades(jdbc);
        // A completed trade created before notifications was added stays visible without sending a late alert.
        jdbc.update("insert into auction_trade_confirmation (auction_id,seller_confirmed_at,buyer_confirmed_at) values (?,?,?)",
                completed, Timestamp.from(NOW), Timestamp.from(NOW));
        assertThat(trades.confirm(completed, "history-member", NOW.plusSeconds(50))).isTrue();
        assertThat(new JdbcAuctionNotifications(jdbc).find("history-member", null, null, 20)).isEmpty();
        assertThat(trades.history("history-member", JdbcAuctionTrades.Role.SELLER, JdbcAuctionTrades.HistoryState.PENDING,
                null, null, 20)).singleElement().satisfies(trade -> {
            assertThat(trade.auctionId()).isEqualTo(pending);
            assertThat(trade.status()).isEqualTo(JdbcAuctionTrades.Status.AWAITING_BOTH);
        });
        assertThat(trades.history("history-member", JdbcAuctionTrades.Role.BUYER, JdbcAuctionTrades.HistoryState.COMPLETED,
                null, null, 20)).singleElement().extracting(JdbcAuctionTrades.Trade::auctionId).isEqualTo(completed);
        assertThat(trades.history("stranger", null, null, null, null, 20)).isEmpty();
        var first = trades.history("history-member", null, null, null, null, 1).getFirst();
        var second = trades.history("history-member", null, null, first.soldAt(), first.auctionId(), 1).getFirst();
        assertThat(List.of(first.auctionId(), second.auctionId())).containsExactlyInAnyOrder(pending, completed);
        assertThat(trades.history("history-member", null, null, second.soldAt(), second.auctionId(), 1)).isEmpty();
    }

    private static UUID listing(String seller, String status, Instant startsAt, Instant endsAt) {
        UUID product = UUID.randomUUID();
        UUID auction = UUID.randomUUID();
        jdbc.update("""
                insert into product (product_id,seller_id,title,description,category_id,condition_grade,status,version,created_at,updated_at)
                values (?,?,'필름 카메라','테스트를 위한 충분한 설명입니다.','DIGITAL','GOOD','PUBLISHED',1,?,?)
                """, product, seller, Timestamp.from(NOW), Timestamp.from(NOW));
        jdbc.update("""
                insert into product_image (image_id,product_id,object_key,display_order,created_at)
                values (?,?,'products/camera.jpg',0,?)
                """, UUID.randomUUID(), product, Timestamp.from(NOW));
        jdbc.update("""
                insert into auction (auction_id,product_id,seller_id,status,starting_price,current_price,starts_at,ends_at,created_at,updated_at)
                values (?,?,?,?,10000,17000,?,?,?,?)
                """, auction, product, seller, status, Timestamp.from(startsAt), Timestamp.from(endsAt),
                Timestamp.from(NOW), Timestamp.from(NOW));
        return auction;
    }
}
