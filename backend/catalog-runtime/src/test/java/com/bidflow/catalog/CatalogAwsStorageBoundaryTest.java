package com.bidflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bidflow.application.listing.CutoverProof;
import com.bidflow.application.listing.ListingRegistrationUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;

class CatalogAwsStorageBoundaryTest {
    private static final String TLS = "?sslmode=verify-full&sslrootcert=/etc/bidflow/rds-ca.pem";
    private static final String URL = "jdbc:postgresql://fixture.example.ap-northeast-1.rds.amazonaws.com:5432/bidflow_catalog" + TLS;

    @Test void validatesBeforeOpeningAConnectionAndAssemblesOnlyAReadOnlyDedicatedPool() {
        var env = settings();
        assertThatCode(() -> CatalogAwsStorageConfiguration.requireAws(env)).doesNotThrowAnyException();
        var config = new CatalogAwsStorageConfiguration();
        try (var pool = config.catalogAwsDataSource(env); var storage = config.catalogAwsStorage(env)) {
            assertThat(pool.getJdbcUrl()).isEqualTo(URL);
            assertThat(pool.getUsername()).isEqualTo("bidflow_catalog_runtime");
            assertThat(pool.isReadOnly()).isTrue();
            assertThat(pool.getHikariPoolMXBean()).isNull(); // No JDBC connection opened by this check.
            assertThat(storage).isNotNull();
        }
    }

    @Test void rejectsOtherDatabasesAccountsAndTlsOverridesWithoutEchoingInputs() {
        for (String value : new String[] {
                URL.replace("bidflow_catalog", "bidflow"),
                URL.replace("5432", "65536"),
                URL.replace("fixture.example.ap-northeast-1.rds.amazonaws.com", "127.0.0.1"),
                URL.replace("verify-full", "require"), URL + "&sslmode=disable",
                URL.replace("/etc/bidflow/rds-ca.pem", "/tmp/alternate.pem")
        }) {
            var env = settings().withProperty("spring.datasource.url", value);
            assertThatThrownBy(() -> CatalogAwsStorageConfiguration.requireAws(env))
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(value);
        }
        for (String user : new String[] {"bidflow_auction_runtime", "bidflow_catalog_owner", "postgres"}) {
            assertThatThrownBy(() -> CatalogAwsStorageConfiguration.requireAws(
                    settings().withProperty("spring.datasource.username", user))).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void rejectsMigrationKafkaLocalStorageAndMissingBucket() {
        for (String key : new String[] {"spring.flyway.url", "spring.datasource.hikari.jdbc-url", "spring.kafka.bootstrap-servers",
                "bidflow.catalog.storage.endpoint", "BIDFLOW_CATALOG_STORAGE_ACCESS_KEY", "AWS_ACCESS_KEY_ID"}) {
            assertThatThrownBy(() -> CatalogAwsStorageConfiguration.requireAws(settings().withProperty(key, "unapproved")))
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("unapproved");
        }
        assertThatThrownBy(() -> CatalogAwsStorageConfiguration.requireAws(settings().withProperty("spring.flyway.enabled", "true")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> CatalogAwsStorageConfiguration.requireAws(settings().withProperty("spring.autoconfigure.exclude", "")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> CatalogAwsStorageConfiguration.requireAws(settings().withProperty("bidflow.catalog.aws-images-bucket", "local")))
                .isInstanceOf(IllegalStateException.class);
        var mixed = settings();
        mixed.addActiveProfile("local-catalog");
        assertThatThrownBy(() -> CatalogAwsStorageConfiguration.requireAws(mixed)).isInstanceOf(IllegalStateException.class);
    }

    @Test void blocksWritesEvenWithTheCorrectServiceProofUntilTheAwsEventPathIsReady() {
        try (var guard = new CatalogCutoverGuard(AwsCatalogReceiverTest.settings()
                .withProperty("bidflow.catalog.aws-auction-origin", "https://auction-fixture.invalid"))) {
            var request = new MockHttpServletRequest();
            request.addHeader(CutoverProof.HEADER, "ab".repeat(32));
            assertThatThrownBy(() -> guard.require(request, true))
                    .isInstanceOf(ListingRegistrationUnavailableException.class).hasNoCause();
        }
    }

    private static MockEnvironment settings() {
        return AwsCatalogReceiverTest.settings().withProperty("spring.datasource.url", URL)
                .withProperty("spring.datasource.username", "bidflow_catalog_runtime")
                .withProperty("spring.datasource.password", "synthetic-password")
                .withProperty("spring.flyway.enabled", "false")
                .withProperty("spring.sql.init.mode", "never")
                .withProperty("spring.autoconfigure.exclude", "org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration")
                .withProperty("bidflow.catalog.aws-images-bucket", "bidflow-verification-123456789012-images");
    }
}
