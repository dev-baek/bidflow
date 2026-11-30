package com.bidflow.adapters.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bidflow.application.bid.BidRequestCommand;
import com.bidflow.application.bid.BidSettlementCommand;
import com.bidflow.application.bid.DirectBidResult;
import com.bidflow.application.bid.DirectBidResultCode;
import com.bidflow.application.listing.ListingImageRegistration;
import com.bidflow.application.listing.ListingRegistrationResult;
import com.bidflow.application.listing.NewListingRegistration;
import com.bidflow.application.listing.OutboxRegistration;
import com.bidflow.domain.listing.Auction;
import com.bidflow.domain.listing.AuctionStatus;
import com.bidflow.domain.listing.ConditionGrade;
import com.bidflow.domain.listing.ProductDraft;
import com.bidflow.event.EventContractValidator;
import com.bidflow.event.EventEnvelope;
import com.bidflow.event.SearchStateEvent;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class JdbcSearchStateOutboxIntegrationTest {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17.5-alpine");
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private static final Instant END = NOW.plusSeconds(600);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final UUID LEGACY_PRODUCT = UUID.randomUUID();
    private static JdbcTemplate jdbc;
    private static TransactionTemplate transaction;

    @BeforeAll static void migrate() {
        var ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(ds);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(ds));
        Flyway.configure().dataSource(ds).target("11").load().migrate();
        jdbc.update("""
                insert into product (product_id,seller_id,title,description,category_id,condition_grade,status,created_at,updated_at)
                values (?, 'seller', 'legacy', 'legacy description', 'DIGITAL', 'GOOD', 'PUBLISHED', now(), now())
                """, LEGACY_PRODUCT);
        Flyway.configure().dataSource(ds).load().migrate();
    }

    @Test void existingProductStartsAtZeroWithoutRepublishingHistory() {
        assertThat(jdbc.queryForObject("select search_version from product where product_id=?", Long.class, LEGACY_PRODUCT)).isZero();
        assertThat(searchRows(LEGACY_PRODUCT)).isEmpty();
    }

    @Test void publishesFullPublicStatesThenOneHiddenStateAndIgnoresDuplicatesAndRejections() throws Exception {
        var listing = register();
        UUID auctionId = listing.auction().auctionId();
        UUID productId = listing.auction().productId();
        var ledger = new JdbcBidLedgerRepository(jdbc, transaction, MAPPER, UUID::randomUUID);
        var first = bid(auctionId, 1_010L, END, 2L, DirectBidResultCode.ACCEPTED);
        assertThat(ledger.persist(first)).contains(DirectBidResultCode.ACCEPTED);
        assertThat(ledger.persist(first)).isEmpty();
        assertThat(ledger.persist(bid(auctionId, 1_000L, END, 2L, DirectBidResultCode.BID_TOO_LOW)))
                .contains(DirectBidResultCode.BID_TOO_LOW);
        assertThat(ledger.persist(bid(auctionId, 2_010L, END.plusSeconds(300), 3L, DirectBidResultCode.ACCEPTED)))
                .contains(DirectBidResultCode.ACCEPTED);
        var closer = new JdbcAuctionCloseRepository(jdbc, transaction, MAPPER, UUID::randomUUID);
        closer.closeExpired(END.plusSeconds(300), 10);

        var rows = searchRows(productId);
        assertThat(rows).hasSize(4);
        assertThat(rows).extracting(row -> row.get("partition_key")).containsOnly(productId.toString());
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            Map<String, Object> payload = MAPPER.readValue(row.get("payload").toString(), new TypeReference<>() {});
            assertThat(payload).containsEntry("searchVersion", i + 1).containsEntry("searchable", i < 3);
            var envelope = new EventEnvelope<>((UUID) row.get("event_id"), row.get("event_type").toString(), 1, NOW, "test", payload);
            assertThat(EventContractValidator.validate(SearchStateEvent.TOPIC, productId.toString(), envelope)).isEmpty();
            if (i < 3) {
                assertThat(payload).containsEntry("auctionId", auctionId.toString()).containsEntry("hasThumbnail", true)
                        .containsEntry("currentPrice", List.of(10, 1010, 2010).get(i));
                assertThat(Instant.parse(payload.get("endsAt").toString())).isEqualTo(i == 2 ? END.plusSeconds(300) : END);
            }
        }
        assertThat(jdbc.queryForList("select event_type from outbox_event where aggregate_id=? and topic='bid-event'", String.class, auctionId))
                .containsExactlyInAnyOrder("BidAccepted", "BidRejected", "BidAccepted", "AuctionExtended", "AuctionEnded");
    }

    @Test void searchOutboxFailureRollsBackPriceVersionAndExistingBidEvent() {
        var listing = register();
        UUID auctionId = listing.auction().auctionId();
        UUID productId = listing.auction().productId();
        var sequence = new AtomicInteger();
        var ledger = new JdbcBidLedgerRepository(jdbc, transaction, MAPPER,
                () -> sequence.incrementAndGet() == 3 ? listing.outbox().eventId() : UUID.randomUUID());
        var command = bid(auctionId, 1_010L, END, 2L, DirectBidResultCode.ACCEPTED);

        assertThatThrownBy(() -> ledger.persist(command)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(jdbc.queryForObject("select current_price from auction where auction_id=?", Long.class, auctionId)).isEqualTo(10L);
        assertThat(jdbc.queryForObject("select search_version from product where product_id=?", Long.class, productId)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("select status from bid_request where bid_request_id=?", String.class, command.bidRequestId())).isEqualTo("RECEIVED");
        assertThat(jdbc.queryForList("select event_type from outbox_event where topic='bid-event' and aggregate_id=?", String.class, auctionId)).isEmpty();
        assertThat(searchRows(productId)).hasSize(1);
    }

    private static List<Map<String, Object>> searchRows(UUID productId) {
        return jdbc.queryForList("""
                select event_id,event_type,partition_key,payload::text from outbox_event
                where topic = ? and aggregate_id = ? order by (payload->>'searchVersion')::bigint
                """, SearchStateEvent.TOPIC, productId);
    }

    private static NewListingRegistration register() {
        UUID productId = UUID.randomUUID();
        UUID auctionId = UUID.randomUUID();
        String key = "products/private-seller/test-object";
        var listing = new NewListingRegistration("private-seller", productId.toString(), "f".repeat(64),
                new ListingRegistrationResult(productId, auctionId, "SCHEDULED"),
                new ProductDraft("카메라", "검색 이벤트 검증에 사용하는 상품입니다.", "DIGITAL", ConditionGrade.GOOD, List.of(key)),
                new Auction(auctionId, productId, "private-seller", AuctionStatus.SCHEDULED, 10, 10, NOW, END, 1),
                List.of(new ListingImageRegistration(UUID.randomUUID(), key, 0)),
                new OutboxRegistration(UUID.randomUUID(), productId, "test", "ListingPublished", "{}", NOW));
        new JdbcListingRegistrationRepository(jdbc, transaction).save(listing);
        return listing;
    }

    private static BidSettlementCommand bid(UUID auctionId, long amount, Instant endsAt, long version, DirectBidResultCode code) {
        UUID request = UUID.randomUUID();
        new JdbcBidRequestRepository(jdbc, transaction).saveIfAbsent("private-bidder", request.toString(), "f".repeat(64),
                "test", request, new BidRequestCommand(auctionId, "DIRECT", amount));
        return new BidSettlementCommand(request, auctionId, "private-bidder", amount,
                new DirectBidResult(code, amount, "private-bidder", amount, endsAt, version), NOW, "test");
    }
}
