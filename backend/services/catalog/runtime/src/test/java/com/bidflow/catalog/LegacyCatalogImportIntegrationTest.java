package com.bidflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.bidflow.adapters.persistence.JdbcPublicAuctionImageReader;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class LegacyCatalogImportIntegrationTest {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:17.5-alpine")
            .withDatabaseName("bidflow");
    private static final String PRODUCT = "30000000-0000-0000-0000-000000000001";
    private static final String AUCTION = "30000000-0000-0000-0000-000000000002";
    private static final String PHOTO = "30000000-0000-0000-0000-000000000003";
    private static final String HASH = "ab".repeat(32);

    @Test
    void copiesTheFrozenLegacySnapshotWithoutRecreatingAuctionsOrAcceptingDrift() throws Exception {
        sql("bidflow", "create database bidflow_catalog");
        migrate("bidflow", "db/migration");
        migrate("bidflow_catalog", "db/catalog");
        sql("bidflow", """
                insert into product (product_id,seller_id,title,description,category_id,condition_grade,status,
                    created_at,updated_at,search_version)
                values ('%s','seller','Camera','Legacy camera description','DIGITAL','GOOD','PUBLISHED',now(),now(),18);
                insert into auction (auction_id,product_id,seller_id,status,starting_price,current_price,starts_at,
                    ends_at,created_at,updated_at)
                values ('%s','%s','seller','ENDED',10000,10000,now(),now()+interval '1 hour',now(),now());
                insert into product_image (image_id,product_id,object_key,display_order,created_at)
                values ('%s','%s','products/seller/object,with comma.jpg',3,now());
                insert into listing_idempotency values ('seller','old-key','%s','%s','%s',now());
                """.formatted(PRODUCT, AUCTION, PRODUCT, PHOTO, PRODUCT, HASH, PRODUCT, AUCTION));
        for (String file : new String[] {"export-legacy.sql", "import-legacy.sql", "export-legacy-media-proof.sql",
                "switch-legacy-media.sql", "restore-legacy-media.sql"}) {
            DB.copyFileToContainer(MountableFile.forClasspathResource(file), "/tmp/" + file);
        }

        String source = psql("bidflow"), target = psql("bidflow_catalog");
        assertThat(shell(source + " -f /tmp/export-legacy.sql > /tmp/catalog.csv").getExitCode()).isZero();
        String restore = target + " -f /tmp/import-legacy.sql";
        var partial = shell("sed '$d' /tmp/catalog.csv | " + restore);
        assertThat(partial.getExitCode()).isNotZero();
        assertThat(partial.getStderr()).contains("incomplete Catalog snapshot");
        assertThat(sql("bidflow_catalog", "select count(*) from catalog_product")).isEqualTo("0");
        for (int i = 0; i < 2; i++) {
            var imported = shell(restore + " < /tmp/catalog.csv");
            assertThat(imported.getExitCode()).as(imported.getStderr()).isZero();
        }
        assertThat(sql("bidflow_catalog", """
                select registration_id,product_id,auction_id,state,idempotency_key,payload_hash,hash_version
                from catalog_registration
                """)).isEqualTo(String.join("|", AUCTION, PRODUCT, AUCTION, "CREATED", "old-key", HASH, "1"));
        assertThat(sql("bidflow_catalog", "select image_id,object_key,display_order from catalog_product_image"))
                .isEqualTo(PHOTO + "|products/seller/object,with comma.jpg|3");
        assertThat(sql("bidflow_catalog", "select status from catalog_product")).isEqualTo("PUBLISHED");
        assertThat(sql("bidflow_catalog", "select count(*) from catalog_creation_outbox")).isEqualTo("0");
        assertThat(sql("bidflow", "select search_version from product")).isEqualTo("18");
        assertThat(sql("bidflow", "select count(*) from outbox_event")).isEqualTo("0");

        verifyMediaSwitch(source, target);

        sql("bidflow_catalog", "update catalog_product set title='Drifted'");
        var drift = shell(restore + " < /tmp/catalog.csv");
        assertThat(drift.getExitCode()).isNotZero();
        assertThat(drift.getStderr()).contains("Catalog snapshot mismatch");
        assertThat(sql("bidflow_catalog", "select title from catalog_product")).isEqualTo("Drifted");
        assertThat(sql("bidflow_catalog", "select count(*) from catalog_registration")).isEqualTo("1");

        sql("bidflow_catalog", "update catalog_registration set hash_version=2");
        var nativeRegistration = shell(restore + " < /tmp/catalog.csv");
        assertThat(nativeRegistration.getExitCode()).isNotZero();
        assertThat(nativeRegistration.getStderr()).contains("requires legacy registrations only");
        assertThat(sql("bidflow_catalog", "select hash_version from catalog_registration")).isEqualTo("2");
    }

    private static void verifyMediaSwitch(String source, String target) throws Exception {
        String export = target + " -f /tmp/export-legacy-media-proof.sql > /tmp/media.csv";
        String apply = source + " -f /tmp/switch-legacy-media.sql < /tmp/media.csv";
        String restore = source + " -f /tmp/restore-legacy-media.sql";
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
        var reader = new JdbcPublicAuctionImageReader(jdbc);
        UUID auction = UUID.fromString(AUCTION), photo = UUID.fromString(PHOTO);
        UUID unlinked = UUID.randomUUID();
        sql("bidflow", """
                insert into auction (auction_id,product_id,seller_id,status,starting_price,current_price,
                    starts_at,ends_at,created_at,updated_at)
                select '%s',product_id,seller_id,'ENDED',starting_price,current_price,starts_at,ends_at,created_at,updated_at
                from auction where auction_id='%s'
                """.formatted(unlinked, auction));
        assertThat(reader.findImageIds(auction)).contains(List.of(photo));
        assertThat(shell(export).getExitCode()).isZero();
        assertThat(shell(apply).getStderr()).contains("PAUSED");
        sql("bidflow", "update legacy_listing_write_gate set phase='PAUSED'");

        sql("bidflow_catalog", "update catalog_product_image set display_order=2");
        assertThat(shell(export).getExitCode()).isZero();
        var mismatch = shell(apply);
        assertThat(mismatch.getExitCode()).isNotZero();
        assertThat(mismatch.getStderr()).contains("legacy media proof mismatch");
        assertThat(reader.findImageIds(auction)).contains(List.of(photo));
        sql("bidflow_catalog", "update catalog_product_image set display_order=3");

        assertThat(shell(export).getExitCode()).isZero();
        for (int attempt = 0; attempt < 2; attempt++) {
            var applied = shell(apply);
            assertThat(applied.getExitCode()).as(applied.getStderr()).isZero();
        }
        assertThat(reader.isPublicCatalogAuction(auction)).isTrue();
        assertThat(reader.findImageIds(auction)).isEmpty();
        assertThat(reader.findThumbnailObjectKey(auction)).isEmpty();
        assertThat(reader.isPublicCatalogAuction(unlinked)).isFalse();
        assertThat(reader.findImageIds(unlinked)).contains(List.of(photo));
        sql("bidflow", "update product set status='UNPUBLISHED'");
        assertThat(reader.isPublicCatalogAuction(auction)).isFalse();
        assertThat(reader.findImageIds(auction)).isEmpty();
        sql("bidflow", "update product set status='PUBLISHED'");
        assertThat(sql("bidflow", "select search_version from product")).isEqualTo("18");
        assertThat(shell(restore).getExitCode()).isZero();
        assertThat(reader.findImageIds(auction)).contains(List.of(photo));
        assertThat(shell(apply).getExitCode()).isZero();
        sql("bidflow", "update legacy_listing_write_gate set phase='RETIRED'");
        assertThat(shell(restore).getStderr()).contains("PAUSED");
        assertThat(reader.isPublicCatalogAuction(auction)).isTrue();
    }

    private static void migrate(String database, String path) {
        Flyway.configure().dataSource("jdbc:postgresql://" + DB.getHost() + ":" + DB.getMappedPort(5432) + "/" + database,
                DB.getUsername(), DB.getPassword()).locations("classpath:" + path).load().migrate();
    }

    private static String psql(String database) {
        return "psql -XqAt -v ON_ERROR_STOP=1 -U " + DB.getUsername() + " -d " + database;
    }

    private static org.testcontainers.containers.Container.ExecResult shell(String command) throws Exception {
        return DB.execInContainer("sh", "-c", command);
    }

    private static String sql(String database, String query) throws Exception {
        var result = DB.execInContainer("psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", DB.getUsername(),
                "-d", database, "-c", query);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        return result.getStdout().trim();
    }
}
