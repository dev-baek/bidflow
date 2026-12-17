package com.bidflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bidflow.application.listing.IdempotencyConflictException;
import com.bidflow.application.listing.ListingRegistrationCommand;
import com.bidflow.application.listing.UploadNotReadyException;
import com.bidflow.application.storage.ObjectStorage;
import com.bidflow.application.storage.PresignUploadCommand;
import com.bidflow.application.storage.PresignedUpload;
import com.bidflow.application.storage.StoredObject;
import com.bidflow.event.AuctionCreationEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class CatalogReceiptIntegrationTest {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:17.5-alpine");
    private static final Instant NOW = Instant.parse("2026-11-01T10:00:00Z");
    private static final UUID UPLOAD_ID = UUID.fromString("53fa3db9-b75a-455a-9f19-355ab976180b");
    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;

    @BeforeAll static void migrate() {
        dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/catalog").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
    }

    @BeforeEach void clean() {
        jdbc.execute("""
                truncate catalog_creation_outbox, catalog_product_image, catalog_registration, catalog_product,
                    catalog_member_registration_gate
                """);
    }

    @Test void concurrentRetriesCommitOneReceiptProductImageAndCommand() throws Exception {
        var barrier = new CyclicBarrier(2);
        var service = service(key -> {
            try { barrier.await(5, TimeUnit.SECONDS); } catch (Exception e) { throw new AssertionError(e); }
            return available(key);
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var left = pool.submit(() -> service.accept(command("same", "Camera A"), "alice", NOW, UUID::randomUUID));
            var right = pool.submit(() -> service.accept(command("same", "Camera A"), "alice", NOW, UUID::randomUUID));
            var accepted = left.get(10, TimeUnit.SECONDS);
            assertThat(right.get(10, TimeUnit.SECONDS)).isEqualTo(accepted);
            var receipt = accepted.receipt();
            assertThat(accepted.legacyReplay()).isFalse();
            assertThat(receipt.state()).isEqualTo(CatalogReceipt.State.PENDING);
            assertThat(receipt.auctionId()).isNull();
            assertThat(service.find("alice", "same")).contains(receipt);
            assertThat(service.find("bob", "same")).isEmpty();
            for (String table : List.of("catalog_creation_outbox", "catalog_product_image", "catalog_registration", "catalog_product")) {
                assertThat(jdbc.queryForObject("select count(*) from " + table, Integer.class)).isEqualTo(1);
            }
            assertThat(jdbc.queryForObject("select status from catalog_product", String.class)).isEqualTo("UNPUBLISHED");
            var event = jdbc.queryForMap("select partition_key, event_type, payload::text from catalog_creation_outbox");
            assertThat(event.get("partition_key")).isEqualTo(receipt.productId().toString());
            assertThat(event.get("event_type")).isEqualTo("AuctionCreationRequested");
            var json = new ObjectMapper().readTree((String) event.get("payload"));
            assertThat(json.path("registrationId").asText()).isEqualTo(receipt.registrationId().toString());
            assertThat(json.path("auctionId").asText()).isNotBlank();
            assertThat(json.path("startingPrice").asLong()).isEqualTo(10);
            assertThat(json.path("acceptedAt").asText()).isEqualTo(NOW.toString());
            assertThat(json.has("objectKey")).isFalse();
            assertThat(json.has("idempotencyKey")).isFalse();
        }
    }

    @Test void replayUsesOriginalReceiptBeforeRepeatingUploadOrTimeChecks() {
        var accepted = service(CatalogReceiptIntegrationTest::available)
                .accept(command("same", "Camera A"), "alice", NOW, UUID::randomUUID);
        var noStorage = service(key -> { throw new AssertionError("replay must not call storage"); });
        assertThat(noStorage.accept(command("same", "Camera A"), "alice", NOW.plusSeconds(9999), UUID::randomUUID))
                .isEqualTo(accepted);
        assertThatThrownBy(() -> noStorage.accept(command("same", "Camera B"), "alice", NOW, UUID::randomUUID))
                .isInstanceOf(IdempotencyConflictException.class);
        var other = service(CatalogReceiptIntegrationTest::available)
                .accept(command("same", "Camera B"), "bob", NOW, UUID::randomUUID);
        assertThat(other.receipt().productId()).isNotEqualTo(accepted.receipt().productId());
        assertThatThrownBy(() -> service(key -> Optional.empty())
                .accept(command("missing", "Camera C"), "alice", NOW, UUID::randomUUID))
                .isInstanceOf(UploadNotReadyException.class);
        assertThat(jdbc.queryForObject("select count(*) from catalog_product", Integer.class)).isEqualTo(2);
    }

    @Test void concurrentDifferentEntriesOfTheSameKeyCannotCreateTwoAuctions() throws Exception {
        var barrier = new CyclicBarrier(2);
        var service = service(key -> {
            try { barrier.await(5, TimeUnit.SECONDS); } catch (Exception e) { throw new AssertionError(e); }
            return available(key);
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var attempts = List.of(
                    pool.submit(() -> service.accept(command("same", "Original camera"), "alice", NOW, UUID::randomUUID)),
                    pool.submit(() -> service.accept(command("same", "Re-entered camera"), "alice", NOW, UUID::randomUUID)));
            int accepted = 0;
            for (var attempt : attempts) {
                try {
                    var result = attempt.get(10, TimeUnit.SECONDS);
                    assertThat(service.find("alice", "same")).contains(result.receipt());
                    accepted++;
                } catch (ExecutionException conflict) {
                    assertThat(conflict.getCause()).isInstanceOf(IdempotencyConflictException.class);
                }
            }
            assertThat(accepted).isEqualTo(1);
        }
        assertThat(jdbc.queryForObject("select count(*) from catalog_product", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from catalog_creation_outbox", Integer.class)).isEqualTo(1);
    }

    @Test void rollsBackEverythingWhenCommandCannotBeStoredThenAllowsRetry() {
        jdbc.execute("alter table catalog_creation_outbox add constraint fixture_reject_command check (false) not valid");
        var service = service(CatalogReceiptIntegrationTest::available);
        try {
            assertThatThrownBy(() -> service.accept(command("retry", "Camera A"), "alice", NOW, UUID::randomUUID))
                    .isInstanceOf(DataIntegrityViolationException.class);
            for (String table : List.of("catalog_creation_outbox", "catalog_product_image", "catalog_registration", "catalog_product")) {
                assertThat(jdbc.queryForObject("select count(*) from " + table, Integer.class)).isZero();
            }
        } finally {
            jdbc.execute("alter table catalog_creation_outbox drop constraint fixture_reject_command");
        }
        assertThat(service.accept(command("retry", "Camera A"), "alice", NOW, UUID::randomUUID).receipt().state())
                .isEqualTo(CatalogReceipt.State.PENDING);
    }

    private static Optional<StoredObject> available(String key) { return Optional.of(new StoredObject(key, "image/jpeg", 150)); }

    @Test void pendingRegistrationsBlockFreezeAndStaleOperationsCannotReleaseANewerFence() {
        var service = service(CatalogReceiptIntegrationTest::available);
        var store = new JdbcCatalogReceiptStore(dataSource, new ObjectMapper());
        var pending = service.accept(command("before", "Camera A"), "alice", NOW, UUID::randomUUID).receipt();
        assertThat(store.freezeMemberRegistration("alice", 2)).isFalse();
        UUID auction = jdbc.queryForObject("select auction_id from catalog_registration where registration_id=?",
                UUID.class, pending.registrationId());
        store.applyResult(new AuctionCreationEvent.Result(pending.registrationId(), pending.productId(), auction,
                "START_TIME_PASSED"));

        assertThat(store.freezeMemberRegistration("alice", 2)).isFalse();
        assertThat(store.freezeMemberRegistration("alice", 4)).isTrue();
        assertThat(store.freezeMemberRegistration("alice", 4)).isTrue();
        assertThatThrownBy(() -> store.thawMemberRegistration("alice", 2))
                .isInstanceOf(JdbcCatalogReceiptStore.WithdrawalVersionConflict.class);
        assertThatThrownBy(() -> service.accept(command("late", "Camera B"), "alice", NOW, UUID::randomUUID))
                .isInstanceOf(JdbcCatalogReceiptStore.RegistrationFrozen.class);
        assertThat(service.find("alice", "before").orElseThrow().state()).isEqualTo(CatalogReceipt.State.REJECTED);

        store.thawMemberRegistration("alice", 4);
        assertThat(store.freezeMemberRegistration("alice", 4)).isFalse();
        assertThat(service.accept(command("late", "Camera B"), "alice", NOW, UUID::randomUUID).receipt().state())
                .isEqualTo(CatalogReceipt.State.PENDING);
    }

    @Test void concurrentFirstRegistrationAndFreezeCannotBothSucceed() throws Exception {
        var store = new JdbcCatalogReceiptStore(dataSource, new ObjectMapper());
        var service = service(CatalogReceiptIntegrationTest::available);
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var frozen = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return store.freezeMemberRegistration("alice", 2);
            });
            var accepted = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                try {
                    service.accept(command("race", "Camera A"), "alice", NOW, UUID::randomUUID);
                    return true;
                } catch (JdbcCatalogReceiptStore.RegistrationFrozen blocked) {
                    return false;
                }
            });
            assertThat(frozen.get(10, TimeUnit.SECONDS)).isNotEqualTo(accepted.get(10, TimeUnit.SECONDS));
        }
    }

    @Test void finalizesOnlyTheBoundReceiptAndNeverReversesATerminalResult() {
        var pending = service(CatalogReceiptIntegrationTest::available)
                .accept(command("result", "Camera A"), "alice", NOW, UUID::randomUUID).receipt();
        UUID auction = jdbc.queryForObject("select auction_id from catalog_registration where registration_id=?", UUID.class, pending.registrationId());
        var store = new JdbcCatalogReceiptStore(dataSource, new ObjectMapper());
        assertThatThrownBy(() -> store.applyResult(new AuctionCreationEvent.Result(pending.registrationId(), pending.productId(), UUID.randomUUID(), null)))
                .isInstanceOf(IllegalArgumentException.class);
        var created = new AuctionCreationEvent.Result(pending.registrationId(), pending.productId(), auction, null);
        store.applyResult(created);
        store.applyResult(created);
        assertThatThrownBy(() -> store.applyResult(new AuctionCreationEvent.Result(pending.registrationId(), pending.productId(), auction, "START_TIME_PASSED")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(store.find("alice", "result").orElseThrow().receipt())
                .isEqualTo(new CatalogReceipt(pending.registrationId(), pending.productId(), CatalogReceipt.State.CREATED, auction, null));
        var replay = service(key -> { throw new AssertionError("replay must not call storage"); })
                .accept(command("result", "Camera A"), "alice", NOW.plusSeconds(9999), UUID::randomUUID);
        assertThat(replay.legacyReplay()).isFalse();
        assertThat(replay.receipt().state()).isEqualTo(CatalogReceipt.State.CREATED);
        assertThat(jdbc.queryForObject("select status from catalog_product where product_id=?", String.class, pending.productId()))
                .isEqualTo("PUBLISHED");
    }

    private static CatalogReceiptService service(Function<String, Optional<StoredObject>> head) {
        ObjectStorage storage = new ObjectStorage() {
            @Override public Optional<StoredObject> headObject(String key) { return head.apply(key); }
            @Override public PresignedUpload presignUpload(PresignUploadCommand command) { throw new UnsupportedOperationException(); }
            @Override public URI presignRead(String key) { throw new UnsupportedOperationException(); }
        };
        return new CatalogReceiptService(new JdbcCatalogReceiptStore(dataSource, new ObjectMapper()), storage);
    }

    private static ListingRegistrationCommand command(String key, String title) {
        return new ListingRegistrationCommand(key, title, "Catalog integration fixture", "DIGITAL", "GOOD", 10,
                NOW.plusSeconds(600), NOW.plusSeconds(1200), List.of(UPLOAD_ID));
    }
}
