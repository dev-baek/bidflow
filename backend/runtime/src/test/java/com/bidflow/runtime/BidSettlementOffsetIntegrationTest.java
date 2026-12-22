package com.bidflow.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.bidflow.adapters.persistence.JdbcAuctionCloseRepository;
import com.bidflow.adapters.persistence.JdbcSellerAuctions;
import com.bidflow.adapters.persistence.JdbcAuctionRecoverySnapshotRepository;
import com.bidflow.adapters.persistence.JdbcAutoBidMaximumRepository;
import com.bidflow.adapters.persistence.JdbcBidLedgerRepository;
import com.bidflow.adapters.persistence.JdbcConsumerEventRepository;
import com.bidflow.adapters.persistence.RedisAuctionStateRepository;
import com.bidflow.adapters.persistence.RedisAuctionActiveStateCleaner;
import com.bidflow.adapters.persistence.RedisAutoBidProcessor;
import com.bidflow.adapters.persistence.RedisDirectBidProcessor;
import com.bidflow.application.bid.AuctionRedisState;
import com.bidflow.application.bid.AuctionStateRecoveryService;
import com.bidflow.domain.listing.AuctionStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.event.ConcurrentContainerStoppedEvent;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

@Tag("integration")
@Testcontainers
@SpringJUnitConfig(BidSettlementOffsetIntegrationTest.Fixture.class)
class BidSettlementOffsetIntegrationTest {
    @Container static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17.5-alpine");
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4.5-alpine").withExposedPorts(6379);
    private static final Instant NOW = Instant.parse("2030-01-01T12:00:00Z");
    private static final Instant DEADLINE = NOW.plusSeconds(240);
    private static final String GROUP = DirectBidCommandKafkaListener.LISTENER_ID;
    private static final TopicPartition COMMAND = new TopicPartition("bid-command", 0);
    private static final TopicPartition DLT = new TopicPartition("bid-command.DLT", 0);
    private static final UUID AUCTION = UUID.randomUUID();
    private static final UUID FIRST = UUID.randomUUID();
    private static final UUID SECOND = UUID.randomUUID();
    private static final String RETRY_BIDDER = "retry-bidder";

    @Autowired JdbcTemplate jdbc;
    @Autowired RedisAuctionStateRepository redis;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired KafkaTemplate<Object, Object> kafka;
    @Autowired KafkaListenerEndpointRegistry listeners;
    @Autowired Fixture fixture;

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) throws Exception {
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(COMMAND.topic(), 1, (short) 1), new NewTopic(DLT.topic(), 1, (short) 1)))
                    .all().get(10, TimeUnit.SECONDS);
        }
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.kafka.consumer.auto-offset-reset", () -> "earliest");
        registry.add("spring.kafka.consumer.enable-auto-commit", () -> "false");
        registry.add("spring.kafka.listener.ack-mode", () -> "record");
    }

    @Test
    void keepsFailedSettlementAtItsOffsetThenResumesBothBidsInOrder() throws Exception {
        seedAuction();
        // The real PostgreSQL transaction fails after Lua, while writing the acceptance event.
        jdbc.execute("alter table outbox_event add constraint test_block_accepted check (event_type <> 'BidAccepted') not valid");
        var listener = listeners.getListenerContainer(GROUP);

        try (Admin admin = admin()) {
            long bad = publish(FIRST, "bidder-a", "UNKNOWN", 13_000);
            await().atMost(Duration.ofSeconds(15)).until(() -> committed(admin) == bad + 1);
            assertThat(dltEnd(admin)).isEqualTo(1);

            long blocked = publish(FIRST, "bidder-a", "DIRECT", 13_000);
            long following = publish(SECOND, "bidder-b", "AUTO_MAX", 15_000);
            await().atMost(Duration.ofSeconds(20)).until(() -> !listener.isRunning() || dltEnd(admin) > 1);
            assertThat(dltEnd(admin)).as("An unresolved bid must not be sent to the DLT").isEqualTo(1);
            assertThat(fixture.stopped.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(fixture.attempts.get()).isEqualTo(4);
            assertThat(committed(admin)).isEqualTo(blocked);
            assertThat(requestStatuses()).containsExactly("RECEIVED", "RECEIVED");
            assertThat(ledgerRequests()).isEmpty();
            assertThat(acceptanceVersions()).isEmpty();
            assertThat(jdbc.queryForObject("select count(*) from consumer_event where source_partition = 0 and source_offset in (?, ?)",
                    Integer.class, blocked, following)).isZero();
            assertThat(auctionVersion()).isEqualTo(1);
            assertThat(redis.findByAuctionId(AUCTION)).get().extracting(AuctionRedisState::version).isEqualTo(2L);

            jdbc.execute("alter table outbox_event drop constraint test_block_accepted");
            listener.start();
            await().atMost(Duration.ofSeconds(15)).until(() -> committed(admin) == following + 1);

            assertThat(requestStatuses()).containsExactly("ACCEPTED", "ACCEPTED");
            assertThat(ledgerRequests()).containsExactly(FIRST, SECOND);
            assertThat(acceptanceVersions()).containsExactly(2, 3);
            assertThat(jdbc.queryForList("select source_offset from consumer_event where source_partition = 0 and source_offset in (?, ?) order by source_offset",
                    Long.class, blocked, following))
                    .containsExactly(blocked, following);
            assertThat(auctionVersion()).isEqualTo(3);
            var state = redis.findByAuctionId(AUCTION).orElseThrow();
            assertThat(state.version()).isEqualTo(3);
            assertThat(state.currentPrice()).isEqualTo(14_000);
            assertThat(state.endsAt()).isEqualTo(DEADLINE.plusSeconds(300));
            assertThat(jdbc.queryForObject("select current_price from auction where auction_id = ?", Long.class, AUCTION))
                    .isEqualTo(state.currentPrice());
            assertThat(jdbc.queryForObject("select ends_at from auction where auction_id = ?", Timestamp.class, AUCTION).toInstant())
                    .isEqualTo(state.endsAt());
            assertThat(dltEnd(admin)).isEqualTo(1);

            var close = new JdbcAuctionCloseRepository(jdbc, Fixture.transaction(jdbc), new ObjectMapper(), UUID::randomUUID);
            assertThat(close.closeExpired(DEADLINE, 1)).isZero();
            assertThat(close.closeExpired(state.endsAt(), 1)).isEqualTo(1);
            assertThat(jdbc.queryForMap("select outcome, winner_id, final_price from auction_result where auction_id = ?", AUCTION))
                    .containsEntry("outcome", "SOLD").containsEntry("winner_id", "bidder-b").containsEntry("final_price", 14_000L);
        }
    }

    private static Stream<Arguments> bidRetryCases() {
        var ended = new RetryExpectation("REJECTED", "AUCTION_ENDED", 0, 12_000L, 1L, null,
                List.of("BidRejected"), "UNSOLD", null);
        var accepted = new RetryExpectation("ACCEPTED", null, 0, 13_000L, 2L, RETRY_BIDDER,
                List.of("BidAccepted"), "SOLD", 13_000L);
        var extended = new RetryExpectation("ACCEPTED", null, 300, 13_000L, 2L, RETRY_BIDDER,
                List.of("BidAccepted", "AuctionExtended"), "SOLD", 13_000L);
        return Stream.of(
                Arguments.of("DIRECT", false, -1L, 0L, ended),
                Arguments.of("DIRECT", true, -1L, 0L, ended),
                Arguments.of("DIRECT", false, -1L, 1L, ended),
                Arguments.of("DIRECT", true, -1L, 1L, ended),
                Arguments.of("AUTO_MAX", false, -301L, -300L, accepted),
                Arguments.of("AUTO_MAX", true, -301L, -300L, accepted),
                Arguments.of("AUTO_MAX", false, -301L, -299L, extended),
                Arguments.of("AUTO_MAX", true, -301L, -299L, extended));
    }

    private record RetryExpectation(String decision, String rejectionReason, long extensionSeconds,
                                    long currentPrice, long version, String winnerId, List<String> outboxEvents,
                                    String closeOutcome, Long finalPrice) {}

    @ParameterizedTest(name = "{0}, Redis lost={1}, retry at deadline {3}s")
    @MethodSource("bidRetryCases")
    void reevaluatesAnUncommittedBidUsingTheCurrentClockWhetherOrNotRedisSurvived(
            String kind, boolean redisLost, long firstSecondsFromEnd, long retrySecondsFromEnd, RetryExpectation expected) {
        var auction = UUID.randomUUID();
        var request = UUID.randomUUID();
        var firstTime = DEADLINE.plusSeconds(firstSecondsFromEnd);
        var retryTime = DEADLINE.plusSeconds(retrySecondsFromEnd);
        seedAuction(auction);
        seedRequest(auction, request, RETRY_BIDDER, kind, 13_000);
        var cleaner = new RedisAuctionActiveStateCleaner(redisTemplate);
        var record = new ConsumerRecord<>(COMMAND.topic(), 1, 0L, auction.toString(), event(request, auction, RETRY_BIDDER, kind, 13_000));

        jdbc.execute("alter table outbox_event add constraint test_fail_bid_retry check (event_type <> 'BidAccepted') not valid");
        try {
            var first = settlementAt(firstTime);
            assertThatThrownBy(() -> first.consume(record)).isInstanceOf(DirectBidCommandKafkaListener.SettlementFailure.class);
            assertThat(redis.findByAuctionId(auction)).get().extracting(AuctionRedisState::version).isEqualTo(2L);
        } finally {
            jdbc.execute("alter table outbox_event drop constraint test_fail_bid_retry");
        }
        assertThat(jdbc.queryForObject("select status from bid_request where bid_request_id = ?", String.class, request)).isEqualTo("RECEIVED");
        if (redisLost) cleaner.clear(auction);

        var retry = settlementAt(retryTime);
        retry.consume(record);
        settlementAt(retryTime.plusSeconds(1)).consume(record);

        var expectedEnd = DEADLINE.plusSeconds(expected.extensionSeconds());
        assertThat(jdbc.queryForList("select decision, rejection_reason from bid_ledger where bid_request_id = ?", request))
                .singleElement().satisfies(row -> {
                    assertThat(row.get("decision")).isEqualTo(expected.decision());
                    assertThat(row.get("rejection_reason")).isEqualTo(expected.rejectionReason());
                });
        assertThat(jdbc.queryForMap("select current_price, version, ends_at, current_winner_id from auction where auction_id = ?", auction))
                .containsEntry("current_price", expected.currentPrice()).containsEntry("version", expected.version())
                .containsEntry("ends_at", Timestamp.from(expectedEnd)).containsEntry("current_winner_id", expected.winnerId());
        assertThat(jdbc.queryForList("select event_type from outbox_event where aggregate_id = ? and topic = 'bid-event'", String.class, auction))
                .containsExactlyInAnyOrderElementsOf(expected.outboxEvents());
        if ("REJECTED".equals(expected.decision())) assertThat(redis.findByAuctionId(auction)).isEmpty();
        var closer = new JdbcAuctionCloseRepository(jdbc, Fixture.transaction(jdbc), new ObjectMapper(), UUID::randomUUID);
        closer.closeExpired(expectedEnd, 10);
        assertThat(jdbc.queryForMap("select outcome, winner_id, final_price from auction_result where auction_id = ?", auction))
                .containsEntry("outcome", expected.closeOutcome())
                .containsEntry("winner_id", expected.winnerId()).containsEntry("final_price", expected.finalPrice());
    }

    @Test
    void usesTheEditedScheduleAndPriceWhenRedisHasTheOldScheduledSnapshot() {
        UUID auction = UUID.randomUUID();
        UUID early = UUID.randomUUID();
        UUID later = UUID.randomUUID();
        Instant newStart = NOW.plusSeconds(1200);
        Instant newEnd = NOW.plusSeconds(3600);
        seedAuction(auction);
        jdbc.update("update auction set status = 'SCHEDULED', starts_at = ?, ends_at = ? where auction_id = ?",
                Timestamp.from(NOW.plusSeconds(60)), Timestamp.from(NOW.plusSeconds(900)), auction);
        redis.save(new AuctionRedisState(auction, AuctionStatus.SCHEDULED, 12_000, "", 12_000,
                NOW.plusSeconds(60), NOW.plusSeconds(900), 1), Duration.ofHours(25));
        var seller = new JdbcSellerAuctions(jdbc, Fixture.transaction(jdbc), Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(seller.update(auction, "seller", 1, new JdbcSellerAuctions.Terms(17_000, newStart, newEnd), "offset-test"))
                .isEqualTo(JdbcSellerAuctions.Result.OK);

        seedRequest(auction, early, "bidder-a", "DIRECT", 19_000);
        settlementAt(NOW.plusSeconds(60)).consume(new ConsumerRecord<>("bid-command", 0, 1000, auction.toString(),
                event(early, auction, "bidder-a", "DIRECT", 19_000)));
        assertThat(jdbc.queryForObject("select rejection_reason from bid_ledger where bid_request_id = ?", String.class, early))
                .isEqualTo("AUCTION_NOT_STARTED");
        assertThat(redis.findByAuctionId(auction)).get().extracting(AuctionRedisState::version).isEqualTo(1L);

        seedRequest(auction, later, "bidder-a", "DIRECT", 19_000);
        settlementAt(newStart).consume(new ConsumerRecord<>("bid-command", 0, 1001, auction.toString(),
                event(later, auction, "bidder-a", "DIRECT", 19_000)));
        assertThat(jdbc.queryForMap("select decision, auction_version from bid_ledger where bid_request_id = ?", later))
                .containsEntry("decision", "ACCEPTED").containsEntry("auction_version", 3L);
        assertThat(redis.findByAuctionId(auction)).get().extracting(AuctionRedisState::endsAt).isEqualTo(newEnd);
    }

    @Test
    void publishesOnlyTheCatalogRevisionThatPassesTheAuctionClockAndVersionFence() {
        UUID auction = UUID.randomUUID();
        UUID approved = UUID.randomUUID();
        UUID pending = UUID.randomUUID();
        Instant start = NOW.plusSeconds(600);
        seedAuction(auction);
        jdbc.update("""
                update product set description=null, condition_grade=null, catalog_has_thumbnail=true
                where product_id=(select product_id from auction where auction_id=?)
                """, auction);
        jdbc.update("update auction set status='SCHEDULED', starts_at=?, ends_at=? where auction_id=?",
                Timestamp.from(start), Timestamp.from(start.plusSeconds(1200)), auction);
        var transaction = Fixture.transaction(jdbc);
        var before = new JdbcSellerAuctions(jdbc, transaction, Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(before.updateProduct(auction, "seller", 1, "Prepared in Catalog", List.of(), approved, "offset-test"))
                .isEqualTo(JdbcSellerAuctions.Result.OK);
        assertThat(before.updateProduct(auction, "seller", 1, "Stale Catalog edit", List.of(), pending, "offset-test"))
                .isEqualTo(JdbcSellerAuctions.Result.VERSION_MISMATCH);
        var atStart = new JdbcSellerAuctions(jdbc, transaction, Clock.fixed(start, ZoneOffset.UTC));
        assertThat(atStart.updateProduct(auction, "seller", 2, "Late Catalog edit", List.of(), pending, "offset-test"))
                .isEqualTo(JdbcSellerAuctions.Result.NOT_EDITABLE);
        assertThat(atStart.find(auction, "seller")).get().extracting(JdbcSellerAuctions.Entry::revision).isEqualTo(approved);
    }

    private DirectBidCommandKafkaListener settlementAt(Instant now) {
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        var tx = Fixture.transaction(jdbc);
        var mapper = new ObjectMapper();
        var recovery = new AuctionStateRecoveryService(new JdbcAuctionRecoverySnapshotRepository(jdbc), redis,
                new RedisAuctionActiveStateCleaner(redisTemplate));
        return new DirectBidCommandKafkaListener(mapper, new RedisDirectBidProcessor(redisTemplate), new RedisAutoBidProcessor(redisTemplate),
                new JdbcBidLedgerRepository(jdbc, tx, mapper, UUID::randomUUID), new JdbcAutoBidMaximumRepository(jdbc, clock), recovery,
                new TransactionalConsumerEventProcessor(new JdbcConsumerEventRepository(jdbc), tx), clock,
                new ScheduledBidGate(jdbc, redis, recovery, clock));
    }

    private void seedAuction() {
        seedAuction(AUCTION);
        seedRequest(AUCTION, FIRST, "bidder-a", "DIRECT", 13_000);
        seedRequest(AUCTION, SECOND, "bidder-b", "AUTO_MAX", 15_000);
    }

    private void seedAuction(UUID auction) {
        UUID product = UUID.randomUUID();
        jdbc.update("""
                insert into product (product_id, seller_id, title, description, category_id, condition_grade, status, version, created_at, updated_at)
                values (?, 'seller', 'Test item', 'Test auction for offset recovery', 'DIGITAL', 'GOOD', 'PUBLISHED', 1, ?, ?)
                """, product, Timestamp.from(NOW), Timestamp.from(NOW));
        jdbc.update("""
                insert into auction (auction_id, product_id, seller_id, status, starting_price, current_price, starts_at, ends_at, version, created_at, updated_at)
                values (?, ?, 'seller', 'ACTIVE', 12000, 12000, ?, ?, 1, ?, ?)
                """, auction, product, Timestamp.from(NOW.minusSeconds(600)), Timestamp.from(DEADLINE), Timestamp.from(NOW), Timestamp.from(NOW));
        redis.save(new AuctionRedisState(auction, AuctionStatus.ACTIVE, 12_000, "", 12_000,
                NOW.minusSeconds(600), DEADLINE, 1), Duration.ofHours(25));
    }

    private void seedRequest(UUID auction, UUID id, String bidder, String kind, long amount) {
        jdbc.update("""
                insert into bid_request (bid_request_id, auction_id, bidder_id, bid_kind, amount, status, requested_at, correlation_id)
                values (?, ?, ?, ?, ?, 'RECEIVED', ?, 'offset-test')
                """, id, auction, bidder, kind, amount, Timestamp.from(NOW));
    }

    private long publish(UUID request, String bidder, String kind, long amount) throws Exception {
        return kafka.send(COMMAND.topic(), 0, AUCTION.toString(), event(request, AUCTION, bidder, kind, amount))
                .get(10, TimeUnit.SECONDS).getRecordMetadata().offset();
    }

    private static String event(UUID request, UUID auction, String bidder, String kind, long amount) {
        return """
                {"eventId":"%s","eventType":"BidCommandRequested","schemaVersion":1,"occurredAt":"%s","correlationId":"offset-test",
                 "payload":{"bidRequestId":"%s","auctionId":"%s","bidderId":"%s","bidKind":"%s","amount":%d,"requestedAt":"%s"}}
                """.formatted(UUID.randomUUID(), NOW, request, auction, bidder, kind, amount, NOW);
    }

    private List<String> requestStatuses() {
        return jdbc.queryForList("select status from bid_request where auction_id = ? order by amount", String.class, AUCTION);
    }

    private List<UUID> ledgerRequests() {
        return jdbc.queryForList("select bid_request_id from bid_ledger where auction_id = ? order by current_price", UUID.class, AUCTION);
    }

    private List<Integer> acceptanceVersions() {
        return jdbc.queryForList("""
                select (payload->>'auctionVersion')::int as version from outbox_event
                 where aggregate_id = ? and event_type = 'BidAccepted' order by version
                """, Integer.class, AUCTION);
    }

    private long auctionVersion() {
        return jdbc.queryForObject("select version from auction where auction_id = ?", Long.class, AUCTION);
    }

    private static Admin admin() {
        return Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()));
    }

    private static long committed(Admin admin) throws Exception {
        var offset = admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS).get(COMMAND);
        return offset == null ? -1 : offset.offset();
    }

    private static long dltEnd(Admin admin) throws Exception {
        return admin.listOffsets(Map.of(DLT, OffsetSpec.latest())).all().get(5, TimeUnit.SECONDS).get(DLT).offset();
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(KafkaAutoConfiguration.class)
    @Import(KafkaFailureConfiguration.class)
    static class Fixture {
        final CountDownLatch stopped = new CountDownLatch(1);
        final AtomicInteger attempts = new AtomicInteger();

        @EventListener
        void onStopped(ConcurrentContainerStoppedEvent event) {
            stopped.countDown();
        }

        @Bean Clock clock() { return Clock.fixed(NOW, ZoneOffset.UTC); }

        @Bean JdbcTemplate jdbc() {
            var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
            Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
            return new JdbcTemplate(source);
        }

        static TransactionTemplate transaction(JdbcTemplate jdbc) {
            return new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        }

        @Bean LettuceConnectionFactory redisConnection() {
            return new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        }

        @Bean StringRedisTemplate redisTemplate(LettuceConnectionFactory connection) { return new StringRedisTemplate(connection); }
        @Bean RedisAuctionStateRepository redisState(StringRedisTemplate redis) { return new RedisAuctionStateRepository(redis); }

        @Bean DirectBidCommandKafkaListener settlement(JdbcTemplate jdbc, StringRedisTemplate redis, Clock clock) {
            var transaction = transaction(jdbc);
            var mapper = new ObjectMapper();
            var direct = new RedisDirectBidProcessor(redis);
            return new DirectBidCommandKafkaListener(mapper, command -> {
                attempts.incrementAndGet();
                return direct.execute(command);
            }, new RedisAutoBidProcessor(redis), new JdbcBidLedgerRepository(jdbc, transaction, mapper, UUID::randomUUID),
                    new JdbcAutoBidMaximumRepository(jdbc, clock), null,
                    new TransactionalConsumerEventProcessor(new JdbcConsumerEventRepository(jdbc), transaction), clock, null);
        }
    }
}
