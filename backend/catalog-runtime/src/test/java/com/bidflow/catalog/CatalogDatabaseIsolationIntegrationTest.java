package com.bidflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        apply("grant-runtime.sql");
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
            rejected(own, user, pass, "select * from flyway_schema_history");
            rejected(own, user, pass, "set role " + service.owner());
        }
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

    private static void rejected(String database, String user, String password, String sql) {
        assertThatThrownBy(() -> {
            try (var conn = DriverManager.getConnection(url(database), user, password); var stmt = conn.createStatement()) {
                stmt.execute(sql);
            }
        }).isInstanceOfSatisfying(SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("42501"));
    }

    private static String url(String database) {
        return "jdbc:postgresql://" + DB.getHost() + ":" + DB.getMappedPort(5432) + "/" + database;
    }

    private record Service(String database, String name, String table, String migrations) {
        String owner() { return "bidflow_" + name + "_owner"; }
        String runtime() { return "bidflow_" + name + "_runtime"; }
        String password(String kind) { return "fixture-" + name + "-" + kind; }
    }
}
