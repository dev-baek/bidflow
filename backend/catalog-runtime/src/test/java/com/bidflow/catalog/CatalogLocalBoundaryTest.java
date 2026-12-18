package com.bidflow.catalog;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class CatalogLocalBoundaryTest {
    @Test void executableRejectsTheIsolatedTestProfile() {
        assertThatThrownBy(() -> CatalogApplication.requireExecutableProfile(local()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void validatesBeforeAnyRuntimeConnection() {
        var config = local();
        assertThatCode(() -> CatalogApplication.requireLocal(config)).doesNotThrowAnyException();
        for (var key : new String[]{"server.address", "spring.datasource.url", "spring.kafka.bootstrap-servers",
                "bidflow.catalog.storage.endpoint"}) {
            var invalid = local().withProperty(key, "192.0.2.10");
            assertThatThrownBy(() -> CatalogApplication.requireLocal(invalid)).isInstanceOf(IllegalStateException.class);
        }
        config.setActiveProfiles("local-catalog", "verification");
        assertThatThrownBy(() -> CatalogApplication.requireLocal(config)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> CatalogApplication.requireLocal(local().withProperty("spring.flyway.url", "jdbc:example")))
                .isInstanceOf(IllegalStateException.class);
    }

    private static MockEnvironment local() {
        var config = new MockEnvironment().withProperty("server.address", "127.0.0.1")
                .withProperty("spring.datasource.url", "jdbc:postgresql://127.0.0.1:15432/bidflow_catalog")
                .withProperty("spring.kafka.bootstrap-servers", "127.0.0.1:19092")
                .withProperty("bidflow.catalog.storage.endpoint", "http://127.0.0.1:8333");
        config.setActiveProfiles("local-catalog");
        return config;
    }
}
