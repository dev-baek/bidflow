package com.bidflow.adapters.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bidflow.application.auction.AuctionCreationDecider;
import com.bidflow.application.bid.BidRequestCommand;
import com.bidflow.application.bid.BidSettlementCommand;
import com.bidflow.application.bid.DirectBidResult;
import com.bidflow.application.bid.DirectBidResultCode;
import com.bidflow.domain.listing.AuctionDraft;
import com.bidflow.event.AuctionCreationEvent;
import com.bidflow.event.EventEnvelope;
import com.bidflow.event.SearchStateEvent;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class JdbcAuctionCreationStoreIntegrationTest {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:17.5-alpine");
    private static final Instant ACCEPTED = Instant.parse("2026-11-01T12:00:00Z");
    private static final Instant START = ACCEPTED.plusSeconds(600);
    private static final Instant END = START.plusSeconds(1200);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static DriverManagerDataSource source;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate transaction;

    @BeforeAll static void migrate() {
        source = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        Flyway.configure().dataSource(source).load().migrate();
    }

    @Test void concurrentRetriesCreateOneAuctionAndStableDecisionResultAndSearchEvents() throws Exception {
        var request = request(true);
        var barrier = new CyclicBarrier(2);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return store(START.minusSeconds(1)).persist(request, "first"); });
            var second = workers.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return store(START.minusSeconds(1)).persist(request, "second"); });
            var receipt = first.get(12, TimeUnit.SECONDS);
            assertThat(second.get(12, TimeUnit.SECONDS)).isEqualTo(receipt);
            assertThat(receipt.reason()).isNull();
            assertThat(store(END.plusSeconds(10)).persist(request, "replay")).isEqualTo(receipt);
            assertThatThrownBy(() -> store(END).persist(new AuctionCreationDecider.Request(request.registrationId(), request.draft(),
                    "Changed title", request.categoryId(), true, ACCEPTED), "invalid"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("conflicting auction creation request");
            assertThatThrownBy(() -> store(ACCEPTED).persist(new AuctionCreationDecider.Request(UUID.randomUUID(), request.draft(),
                    request.title(), request.categoryId(), true, ACCEPTED), "collision"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("conflicting auction creation request");
            assertThat(jdbc.queryForObject("select count(*) from auction where product_id=?", Integer.class, request.draft().productId())).isEqualTo(1);
            assertThat(result(request, receipt)).isEqualTo(new AuctionCreationEvent.Result(request.registrationId(), request.draft().productId(),
                    request.draft().auctionId(), null));
            assertThat(search(request)).hasSize(1);
            assertThat(jdbc.queryForObject("select count(*) from product_image where product_id=?", Integer.class, request.draft().productId())).isZero();
            assertThat(new JdbcProductSearchDocumentSource(jdbc).findByProductId(request.draft().productId())).isEmpty();
            assertThat(new JdbcAuctionDetailSnapshotReader(jdbc).findByAuctionId(request.draft().auctionId()).orElseThrow().hasThumbnail()).isTrue();
        }
    }

    @Test void lateRejectionWritesOnlyTheResultAndCanBeReplayed() throws Exception {
        var request = request(false);
        var receipt = store(START).persist(request, "late");
        assertThat(receipt.reason()).isEqualTo(AuctionCreationDecider.Reason.START_TIME_PASSED);
        assertThat(result(request, receipt).reasonCode()).isEqualTo("START_TIME_PASSED");
        assertThat(store(ACCEPTED).persist(request, "replay")).isEqualTo(receipt);
        assertThat(jdbc.queryForList("select auction_id from auction where auction_id=?", UUID.class, request.draft().auctionId())).isEmpty();
        assertThat(search(request)).isEmpty();
    }

    @Test void failedResultWriteRollsBackDecisionAuctionAndSearchAndAllowsSameRequestToRetry() {
        var request = request(true);
        jdbc.execute("alter table outbox_event add constraint fixture_no_creation_result check (topic <> 'auction-creation-result') not valid");
        try {
            assertThatThrownBy(() -> store(ACCEPTED).persist(request, "failure")).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(jdbc.queryForList("select registration_id from auction_creation_decision where registration_id=?",
                    UUID.class, request.registrationId())).isEmpty();
            assertThat(jdbc.queryForList("select auction_id from auction where product_id=?", UUID.class, request.draft().productId())).isEmpty();
            assertThat(jdbc.queryForList("select product_id from product where product_id=?", UUID.class, request.draft().productId())).isEmpty();
            assertThat(search(request)).isEmpty();
        } finally {
            jdbc.execute("alter table outbox_event drop constraint fixture_no_creation_result");
        }
        assertThat(store(ACCEPTED).persist(request, "retry").reason()).isNull();
    }

    @Test void firstBidAndCloseKeepSearchVersionsMonotonicForCatalogProducts() throws Exception {
        var request = request(true);
        var draft = request.draft();
        store(ACCEPTED).persist(request, "creation");
        UUID bid = UUID.randomUUID();
        new JdbcBidRequestRepository(jdbc, transaction).saveIfAbsent("bidder", bid.toString(), "a".repeat(64), "bid", bid,
                new BidRequestCommand(draft.auctionId(), "DIRECT", 1010));
        var ledger = new JdbcBidLedgerRepository(jdbc, transaction, JSON, UUID::randomUUID);
        assertThat(ledger.persist(new BidSettlementCommand(bid, draft.auctionId(), "bidder", 1010,
                new DirectBidResult(DirectBidResultCode.ACCEPTED, 1010, "bidder", 1010, END, 2), START, "bid")))
                .contains(DirectBidResultCode.ACCEPTED);
        new JdbcAuctionCloseRepository(jdbc, transaction, JSON, UUID::randomUUID).closeExpired(END, 100);
        var events = search(request);
        assertThat(events).hasSize(3);
        var first = JSON.readTree(events.get(0));
        var active = JSON.readTree(events.get(1));
        var hidden = JSON.readTree(events.get(2));
        assertThat(List.of(first.path("searchVersion").asInt(), active.path("searchVersion").asInt(), hidden.path("searchVersion").asInt()))
                .containsExactly(1, 2, 3);
        assertThat(first.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(active.path("currentPrice").asLong()).isEqualTo(1010);
        assertThat(hidden.path("searchable").booleanValue()).isFalse();
        var lines = new ArrayList<String>();
        new JdbcSearchSnapshot(source).read(lines::add);
        assertThat(lines.stream().filter(line -> line.contains(draft.productId().toString()))).containsExactly(events.get(2));
        assertThat(events.toString()).doesNotContain("sellerId", "objectKey", "catalog-seller");
    }

    @Test void preservesLegacyShapeAndAuctionForeignKeyAndRejectsReusingALegacyProductId() {
        var request = request(false);
        var draft = request.draft();
        assertThatThrownBy(() -> jdbc.update("""
                insert into auction (auction_id,product_id,seller_id,status,starting_price,current_price,starts_at,ends_at,created_at,updated_at)
                values (?,?,'legacy','SCHEDULED',10,10,now(),now()+interval '1 hour',now(),now())
                """, draft.auctionId(), draft.productId())).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                insert into product (product_id,seller_id,title,category_id,status,created_at,updated_at)
                values (?, 'legacy','Legacy camera','DIGITAL','PUBLISHED',now(),now())
                """, draft.productId())).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("""
                insert into product (product_id,seller_id,title,description,category_id,condition_grade,status,created_at,updated_at)
                values (?, 'legacy','Legacy camera','Legacy camera description','DIGITAL','GOOD','PUBLISHED',now(),now())
                """, draft.productId());
        assertThatThrownBy(() -> store(START).persist(request, "reserved-id-conflict"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("conflicting auction creation request");
        assertThat(jdbc.queryForList("select registration_id from auction_creation_decision where registration_id=?", UUID.class,
                request.registrationId())).isEmpty();
    }

    private static AuctionCreationEvent.Result result(AuctionCreationDecider.Request request, JdbcAuctionCreationStore.Receipt receipt) throws Exception {
        var rows = jdbc.queryForList("select event_id,event_type,payload::text from outbox_event where topic=? and aggregate_id=?",
                AuctionCreationEvent.RESULT_TOPIC, request.registrationId());
        assertThat(rows).hasSize(1);
        var row = rows.getFirst();
        assertThat(row.get("event_id")).isEqualTo(receipt.resultEventId());
        Map<String, Object> payload = JSON.readValue(row.get("payload").toString(), new TypeReference<>() { });
        return AuctionCreationEvent.readResult(request.draft().productId().toString(),
                new EventEnvelope<>(receipt.resultEventId(), row.get("event_type").toString(), 1, ACCEPTED, "test", payload));
    }

    private static List<String> search(AuctionCreationDecider.Request request) {
        return jdbc.queryForList("""
                select payload::text from outbox_event where topic=? and aggregate_id=? order by (payload->>'searchVersion')::bigint
                """, String.class, SearchStateEvent.TOPIC, request.draft().productId());
    }

    private static JdbcAuctionCreationStore store(Instant now) {
        return new JdbcAuctionCreationStore(source, JSON, Clock.fixed(now, ZoneOffset.UTC), UUID::randomUUID);
    }

    private static AuctionCreationDecider.Request request(boolean thumbnail) {
        return new AuctionCreationDecider.Request(UUID.randomUUID(),
                new AuctionDraft(UUID.randomUUID(), UUID.randomUUID(), "catalog-seller", 10, START, END), "Catalog camera", "DIGITAL", thumbnail, ACCEPTED);
    }
}
