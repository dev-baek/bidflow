package com.bidflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class CatalogDatabaseIsolationIntegrationTest {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:17.5-alpine")
            .withDatabaseName("postgres")
            .withEnv("AUCTION_OWNER_PASSWORD", "fixture-auction-owner")
            .withEnv("AUCTION_RUNTIME_PASSWORD", "fixture-auction-runtime")
            .withEnv("CATALOG_OWNER_PASSWORD", "fixture-catalog-owner")
            .withEnv("CATALOG_RUNTIME_PASSWORD", "fixture-catalog-runtime");

    @Test
    void separatesMigrationAndRuntimePrivilegesAcrossBothRealSchemas() throws Exception {
        apply("bootstrap.sql");
        var auction = new Service("bidflow", "auction", "auction", "db/migration");
        var catalog = new Service("bidflow_catalog", "catalog", "catalog_registration", "db/catalog");
        for (Service service : new Service[] {auction, catalog}) {
            Flyway.configure().dataSource(url(service.database()), service.owner(), service.password("owner"))
                    .locations("classpath:" + service.migrations()).load().migrate();
            rejected(service.database(), service.runtime(), service.password("runtime"), "select * from " + service.table());
        }
        for (Service service : new Service[] {auction, catalog}) {
            var wrongGrant = runAsOwner(service, service == auction ? catalog.grantFile() : auction.grantFile());
            assertThat(wrongGrant.getExitCode()).isNotZero();
            assertThat(wrongGrant.getStderr()).contains("require the matching database owner");
            for (int attempt = 0; attempt < 2; attempt++) {
                var grant = runAsOwner(service, service.grantFile());
                assertThat(grant.getExitCode()).as("%s: %s", service.grantFile(), grant.getStderr()).isZero();
            }
        }
        apply("grant-runtime.sql");

        for (Service service : new Service[] {auction, catalog}) {
            String own = service.database(), peer = service == auction ? catalog.database() : auction.database();
            String user = service.runtime(), pass = service.password("runtime");
            rejected(peer, user, pass, "select 1");
            rejected(peer, service.owner(), service.password("owner"), "select 1");
            try (var conn = DriverManager.getConnection(url(own), user, pass); var stmt = conn.createStatement()) {
                stmt.executeQuery("select * from " + service.table() + " limit 0").close();
                assertThat(stmt.executeUpdate("delete from " + service.table() + " where false")).isZero();
                try (var grants = stmt.executeQuery("select has_table_privilege('" + service.table() + "', 'INSERT')"
                        + " and has_table_privilege('" + service.table() + "', 'UPDATE')")) {
                    assertThat(grants.next()).isTrue();
                    assertThat(grants.getBoolean(1)).isTrue();
                }
            }
            rejected(own, user, pass, "create table should_not_exist(id int)");
            rejected(own, user, pass, "create temporary table should_not_exist(id int)");
            rejected(own, user, pass, "alter table " + service.table() + " add column should_not_exist int");
            rejected(own, user, pass, "truncate table " + service.table());
            rejected(own, user, pass, "create role should_not_exist");
            rejected(own, user, pass, "select * from flyway_schema_history");
            rejected(own, user, pass, "set role " + service.owner());
        }
        String phase = "update legacy_listing_write_gate set phase=";
        String writes = "update public.legacy_listing_write_gate set catalog_writes_enabled=";
        try (var conn = DriverManager.getConnection(url(auction.database()), auction.runtime(), auction.password("runtime"));
             var stmt = conn.createStatement();
             var gate = stmt.executeQuery("select phase from public.legacy_listing_write_gate where singleton")) {
            assertThat(gate.next()).isTrue();
            assertThat(gate.getString(1)).isEqualTo("LEGACY");
        }
        rejected(auction.database(), auction.runtime(), auction.password("runtime"), phase + "'PAUSED'");
        rejected(auction.database(), auction.runtime(), auction.password("runtime"), "delete from legacy_catalog_media");
        String write = """
                insert into listing_idempotency (seller_id,idempotency_key,payload_hash,product_id,auction_id,created_at)
                values ('fixture','fence',repeat('a',64),'00000000-0000-0000-0000-000000000001',
                        '00000000-0000-0000-0000-000000000002',now())
                """;
        // In LEGACY the restricted runtime passes the fence and reaches the existing FK check.
        rejected(auction.database(), auction.runtime(), auction.password("runtime"), write, "23503");
        try (var conn = DriverManager.getConnection(url(auction.database()), auction.owner(), auction.password("owner"));
             var stmt = conn.createStatement()) {
            assertThat(stmt.executeUpdate(phase + "'PAUSED'")).isEqualTo(1);
            rejected(auction.database(), auction.owner(), auction.password("owner"), writes + "true", "23514");
            rejected(auction.database(), auction.runtime(), auction.password("runtime"), write, "BF001");
            stmt.executeUpdate("""
                    insert into public.outbox_event
                       (event_id, aggregate_type, aggregate_id, topic, partition_key, event_type, schema_version, payload, occurred_at)
                    values (gen_random_uuid(), 'fixture', gen_random_uuid(), 'listing-event', 'fixture', 'fixture', 1, '{}', now()),
                           (gen_random_uuid(), 'fixture', gen_random_uuid(), 'bid-event', 'fixture', 'fixture', 1, '{}', now())
                    """);
            assertCutoverSnapshot(auction, "PAUSED", 2, 1);
            stmt.executeUpdate("update public.outbox_event set published_at = now()");
            assertCutoverSnapshot(auction, "PAUSED", 0, 0);
            assertThat(stmt.executeUpdate(phase + "'LEGACY'")).isEqualTo(1);
            assertThat(stmt.executeUpdate(phase + "'PAUSED'")).isEqualTo(1);
            assertThat(stmt.executeUpdate(phase + "'RETIRED'")).isEqualTo(1);
            try (var gate = stmt.executeQuery("select catalog_writes_enabled from public.legacy_listing_write_gate where singleton")) {
                assertThat(gate.next()).isTrue();
                assertThat(gate.getBoolean(1)).isFalse();
            }
            rejected(auction.database(), auction.runtime(), auction.password("runtime"), writes + "true");
            assertThat(stmt.executeUpdate(writes + "true")).isEqualTo(1);
            assertThat(stmt.executeUpdate(writes + "false")).isEqualTo(1);
        }
        assertCutoverSnapshot(auction, "RETIRED", 0, 0);
        rejected(auction.database(), auction.owner(), auction.password("owner"), phase + "'LEGACY'", "23514");
        rejected(auction.database(), auction.owner(), auction.password("owner"), phase + "'PAUSED'", "23514");
        rejected(auction.database(), auction.runtime(), auction.password("runtime"), write, "BF001");
        var retry = run("bootstrap.sql");
        assertThat(retry.getExitCode()).isNotZero();
        assertThat(retry.getStderr()).contains("requires a fresh local cluster");
    }

    private static void apply(String file) throws Exception {
        var result = run(file);
        assertThat(result.getExitCode()).as("%s: %s", file, result.getStderr()).isZero();
    }

    private static org.testcontainers.containers.Container.ExecResult run(String file) throws Exception {
        DB.copyFileToContainer(MountableFile.forClasspathResource(file), "/tmp/" + file);
        return DB.execInContainer("psql", "-X", "-U", DB.getUsername(), "-d", "postgres", "-f", "/tmp/" + file);
    }

    private static org.testcontainers.containers.Container.ExecResult runAsOwner(Service service, String file) throws Exception {
        DB.copyFileToContainer(MountableFile.forClasspathResource(file), "/tmp/" + file);
        return DB.execInContainer("env", "PGPASSWORD=" + service.password("owner"), "psql", "-X",
                "-h", "127.0.0.1", "-U", service.owner(), "-d", service.database(), "-f", "/tmp/" + file);
    }

    private static void assertCutoverSnapshot(Service service, String phase, int pending, int pendingListings) throws Exception {
        String file = "inspect-auction-cutover.sql";
        DB.copyFileToContainer(MountableFile.forClasspathResource(file), "/tmp/" + file);
        var result = DB.execInContainer("env", "PGPASSWORD=" + service.password("runtime"), "psql", "-XAtq",
                "-h", "127.0.0.1", "-U", service.runtime(), "-d", service.database(), "-f", "/tmp/" + file);
        assertThat(result.getExitCode()).as("%s: %s", file, result.getStderr()).isZero();
        var expected = new ObjectMapper().createObjectNode().put("database", service.database()).put("phase", phase)
                .put("pendingOutbox", pending).put("pendingLegacyListing", pendingListings);
        assertThat(new ObjectMapper().readTree(result.getStdout())).isEqualTo(expected);
    }

    private static void rejected(String database, String user, String password, String sql) {
        rejected(database, user, password, sql, "42501");
    }

    private static void rejected(String database, String user, String password, String sql, String state) {
        assertThatThrownBy(() -> {
            try (var conn = DriverManager.getConnection(url(database), user, password); var stmt = conn.createStatement()) {
                stmt.execute(sql);
            }
        }).isInstanceOfSatisfying(SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo(state));
    }

    private static String url(String database) {
        return "jdbc:postgresql://" + DB.getHost() + ":" + DB.getMappedPort(5432) + "/" + database;
    }

    private record Service(String database, String name, String table, String migrations) {
        String owner() { return "bidflow_" + name + "_owner"; }
        String runtime() { return "bidflow_" + name + "_runtime"; }
        String grantFile() { return "grant-" + name + "-runtime.sql"; }
        String password(String kind) { return "fixture-" + name + "-" + kind; }
    }
}
