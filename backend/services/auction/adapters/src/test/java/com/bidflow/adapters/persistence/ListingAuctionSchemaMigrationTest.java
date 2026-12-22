package com.bidflow.adapters.persistence;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class ListingAuctionSchemaMigrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17.5-alpine");

    @BeforeAll
    static void migrate() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @Test
    void createsListingAuctionAndEventLedgerTables() throws SQLException {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("""
                     select table_name
                     from information_schema.tables
                     where table_schema = 'public'
                     order by table_name
                     """)) {
            ResultSet resultSet = statement.executeQuery();
            var tableNames = new java.util.ArrayList<String>();
            while (resultSet.next()) {
                tableNames.add(resultSet.getString("table_name"));
            }

            assertThat(tableNames).contains(
                    "product",
                    "product_image",
                    "auction",
                    "auction_result",
                    "bid_request",
                    "bid_ledger",
                    "outbox_event"
            );
        }
    }

    @Test
    void createsIndexesForAuctionClosingAndOutboxPublishing() throws SQLException {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("""
                     select indexname
                     from pg_indexes
                     where schemaname = 'public'
                     """)) {
            ResultSet resultSet = statement.executeQuery();
            var indexNames = new java.util.ArrayList<String>();
            while (resultSet.next()) {
                indexNames.add(resultSet.getString("indexname"));
            }

            assertThat(indexNames).contains(
                    "uq_auction_open_product",
                    "ix_auction_seller_status_ends_at",
                    "ix_auction_open_ends_at",
                    "ix_bid_request_auction_requested_at",
                    "ix_outbox_unpublished_occurred_at"
            );
        }
    }

    @Test
    void permitsOnlyOneOpenAuctionForOneProduct() throws SQLException {
        UUID productId = insertProduct();
        insertAuction(productId, "SCHEDULED", Instant.parse("2026-11-12T01:00:00Z"), Instant.parse("2026-11-12T02:00:00Z"));

        assertThatThrownBy(() -> insertAuction(
                productId,
                "ACTIVE",
                Instant.parse("2026-11-12T01:00:00Z"),
                Instant.parse("2026-11-12T02:00:00Z")
        )).isInstanceOf(SQLException.class);
    }

    @Test
    void rejectsInvalidStartingPriceAtDatabaseBoundary() throws SQLException {
        UUID productId = insertProduct();

        assertThatThrownBy(() -> insertAuction(
                productId,
                "SCHEDULED",
                Instant.parse("2026-11-12T01:00:00Z"),
                Instant.parse("2026-11-12T02:00:00Z"),
                9L
        )).isInstanceOf(SQLException.class);
        insertAuction(productId, "SCHEDULED", Instant.parse("2026-11-12T01:00:00Z"), Instant.parse("2026-11-12T02:00:00Z"), 10L);
    }

    @Test
    void preflightDoesNotRewriteOutOfRangeAuctionsAndAllowsClosedHistory() throws SQLException {
        // Later migrations explicitly use public, so keep the upgrade fixture in its own database.
        try (var connection = connection(); var statement = connection.createStatement()) {
            statement.execute("create database legacy_won");
        }
        var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/legacy_won"),
                POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(dataSource).target("10").load().migrate();
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        UUID productId = UUID.randomUUID();
        UUID auctionId = UUID.randomUUID();
        jdbc.update("""
                insert into product (product_id,seller_id,title,description,category_id,condition_grade,status,version,created_at,updated_at)
                values (?,'seller','테스트 상품','테스트를 위한 충분한 설명입니다.','DIGITAL','GOOD','PUBLISHED',1,now(),now())
                """, productId);
        jdbc.update("""
                insert into auction (auction_id,product_id,seller_id,status,starting_price,current_price,starts_at,ends_at,created_at,updated_at)
                values (?,?,'seller','ACTIVE',1000000001,1000000001,now(),now()+interval '1 hour',now(),now())
                """, auctionId, productId);
        var upgrade = Flyway.configure().dataSource(dataSource).load();

        assertThatThrownBy(upgrade::migrate).hasMessageContaining("WON_AMOUNT_RANGE_PREFLIGHT_FAILED");
        assertThat(jdbc.queryForObject("select current_price from auction where auction_id = ?", Long.class, auctionId)).isEqualTo(1_000_000_001L);
        jdbc.update("update auction set status = 'ENDED' where auction_id = ?", auctionId);
        upgrade.migrate();
        assertThat(jdbc.queryForObject("select current_price from auction where auction_id = ?", Long.class, auctionId)).isEqualTo(1_000_000_001L);
        assertThat(jdbc.queryForObject("select catalog_writes_enabled from public.legacy_listing_write_gate where singleton",
                Boolean.class)).isFalse();
    }

    @Test
    void upgradesExistingBidHistoryWithKnownVersionsAndKeepsLegacyRows() throws SQLException {
        try (var connection = connection(); var statement = connection.createStatement()) {
            statement.execute("create database legacy_bid_history");
        }
        var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/legacy_bid_history"),
                POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(dataSource).target("18").load().migrate();
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        UUID productId = UUID.randomUUID();
        UUID auctionId = UUID.randomUUID();
        UUID olderRequest = UUID.randomUUID();
        UUID recentRequest = UUID.randomUUID();
        jdbc.update("""
                insert into product (product_id,seller_id,title,description,category_id,condition_grade,status,version,created_at,updated_at)
                values (?,'seller','테스트 상품','테스트를 위한 충분한 설명입니다.','DIGITAL','GOOD','PUBLISHED',1,now(),now())
                """, productId);
        jdbc.update("""
                insert into auction (auction_id,product_id,seller_id,status,starting_price,current_price,starts_at,ends_at,created_at,updated_at)
                values (?,?,'seller','ACTIVE',10000,11000,now(),now()+interval '1 hour',now(),now())
                """, auctionId, productId);
        for (UUID requestId : java.util.List.of(olderRequest, recentRequest)) {
            jdbc.update("""
                    insert into bid_request (bid_request_id,auction_id,bidder_id,bid_kind,amount,status,requested_at,correlation_id)
                    values (?,?,'viewer','AUTO_MAX',25000,'ACCEPTED',now(),'fixture')
                    """, requestId, auctionId);
            jdbc.update("""
                    insert into bid_ledger (bid_ledger_id,bid_request_id,auction_id,bidder_id,decision,requested_amount,current_price,decided_at)
                    values (?,?,?,'viewer','ACCEPTED',25000,11000,now())
                    """, UUID.randomUUID(), requestId, auctionId);
        }
        jdbc.update("""
                insert into outbox_event (event_id,aggregate_type,aggregate_id,topic,partition_key,correlation_id,event_type,schema_version,payload,occurred_at)
                values (?,'Auction',?,'bid-event',?,'fixture','BidAccepted',1,jsonb_build_object('bidRequestId', ?, 'auctionVersion', 7),now())
                """, UUID.randomUUID(), auctionId, auctionId.toString(), recentRequest.toString());

        Flyway.configure().dataSource(dataSource).load().migrate();

        assertThat(jdbc.queryForObject("select auction_version from bid_ledger where bid_request_id=?", Long.class, recentRequest))
                .isEqualTo(7L);
        assertThat(jdbc.queryForObject("select auction_version from bid_ledger where bid_request_id=?", Long.class, olderRequest))
                .isNull();
        assertThat(jdbc.queryForList("select requested_amount from bid_ledger", Long.class)).containsExactly(25_000L, 25_000L);
    }

    @Test
    void rejectsAnEmptyAuctionPeriodAtDatabaseBoundary() throws SQLException {
        UUID productId = insertProduct();

        assertThatThrownBy(() -> insertAuction(
                productId,
                "SCHEDULED",
                Instant.parse("2026-11-12T01:00:00Z"),
                Instant.parse("2026-11-12T01:00:00Z"),
                1_000L
        )).isInstanceOf(SQLException.class);
    }

    @Test
    void selectsExpiredActiveAuctionsWithSkipLockedQuery() throws SQLException {
        UUID productId = insertProduct();
        UUID auctionId = insertAuction(
                productId,
                "ACTIVE",
                Instant.parse("2026-11-12T01:00:00Z"),
                Instant.parse("2026-11-12T01:30:00Z")
        );

        try (Connection connection = connection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement("""
                    select auction_id
                    from auction
                    where status = 'ACTIVE' and ends_at <= ?
                    order by ends_at
                    for update skip locked
                    limit 10
                    """)) {
                statement.setTimestamp(1, Timestamp.from(Instant.parse("2026-11-12T01:30:00Z")));
                ResultSet resultSet = statement.executeQuery();

                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getObject("auction_id", UUID.class)).isEqualTo(auctionId);
            } finally {
                connection.rollback();
            }
        }
    }

    private static Connection connection() throws SQLException {
        return java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static UUID insertProduct() throws SQLException {
        UUID productId = UUID.randomUUID();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("""
                     insert into product (product_id, seller_id, title, description, category_id, condition_grade, status, version, created_at, updated_at)
                     values (?, 'seller-1', '테스트 상품', '테스트를 위한 충분한 설명입니다.', 'DIGITAL', 'GOOD', 'PUBLISHED', 1, now(), now())
                     """)) {
            statement.setObject(1, productId);
            statement.executeUpdate();
        }
        return productId;
    }

    private static UUID insertAuction(UUID productId, String status, Instant startsAt, Instant endsAt) throws SQLException {
        return insertAuction(productId, status, startsAt, endsAt, 1_000L);
    }

    private static UUID insertAuction(UUID productId, String status, Instant startsAt, Instant endsAt, long startingPrice) throws SQLException {
        UUID auctionId = UUID.randomUUID();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("""
                     insert into auction (auction_id, product_id, seller_id, status, starting_price, current_price, starts_at, ends_at, version, created_at, updated_at)
                     values (?, ?, 'seller-1', ?, ?, ?, ?, ?, 1, now(), now())
                     """)) {
            statement.setObject(1, auctionId);
            statement.setObject(2, productId);
            statement.setString(3, status);
            statement.setLong(4, startingPrice);
            statement.setLong(5, startingPrice);
            statement.setTimestamp(6, Timestamp.from(startsAt));
            statement.setTimestamp(7, Timestamp.from(endsAt));
            statement.executeUpdate();
        }
        return auctionId;
    }
}
