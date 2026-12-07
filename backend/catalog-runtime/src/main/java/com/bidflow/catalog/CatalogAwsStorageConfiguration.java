package com.bidflow.catalog;

import com.bidflow.adapters.storage.S3ObjectStorage;
import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@Profile("catalog-aws")
class CatalogAwsStorageConfiguration {
    private static final String REGION = "ap-northeast-1";
    private static final String ROLE = "bidflow_catalog_runtime";
    private static final String KAFKA_AUTO_CONFIGURATION = "org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration";
    private static final Pattern DATABASE = Pattern.compile(
            "jdbc:postgresql://[a-z0-9-]+\\.[a-z0-9-]+\\.ap-northeast-1\\.rds\\.amazonaws\\.com"
                    + ":([0-9]{1,5})/bidflow_catalog\\?sslmode=verify-full&sslrootcert=/etc/bidflow/rds-ca.pem");

    static void requireAws(Environment env) {
        boolean events = env.matchesProfiles("catalog-aws-events");
        if (!env.matchesProfiles("verification & catalog-aws")
                || env.matchesProfiles("local", "local-catalog", "catalog-cutover", "catalog-creation", "e2e")
                || events != env.matchesProfiles("msk")) {
            throw new IllegalStateException("AWS Catalog requires verification and an explicit managed events profile for Kafka");
        }
        var url = DATABASE.matcher(env.getProperty("spring.datasource.url", ""));
        if (!url.matches() || Integer.parseInt(url.group(1)) < 1 || Integer.parseInt(url.group(1)) > 65_535
                || !ROLE.equals(env.getProperty("spring.datasource.username"))
                || env.getProperty("spring.datasource.password", "").isBlank()) {
            throw new IllegalStateException("AWS Catalog requires its dedicated RDS database, runtime role and verified TLS");
        }
        if (!Boolean.FALSE.equals(env.getProperty("spring.flyway.enabled", Boolean.class))
                || (!events && !KAFKA_AUTO_CONFIGURATION.equals(env.getProperty("spring.autoconfigure.exclude")))
                || !"never".equals(env.getProperty("spring.sql.init.mode"))
                || List.of("spring.flyway.url", "spring.flyway.user", "spring.datasource.jndi-name", "spring.datasource.hikari.jdbc-url",
                        "spring.kafka.bootstrap-servers", "management.server.port",
                        "bidflow.catalog.storage.endpoint", "bidflow.catalog.storage.access-key", "bidflow.catalog.storage.secret-key",
                        "BIDFLOW_CATALOG_STORAGE_ENDPOINT", "BIDFLOW_CATALOG_STORAGE_ACCESS_KEY", "BIDFLOW_CATALOG_STORAGE_SECRET_KEY",
                        "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN",
                        "AWS_PROFILE", "AWS_SHARED_CREDENTIALS_FILE", "AWS_WEB_IDENTITY_TOKEN_FILE")
                        .stream().anyMatch(env::containsProperty)) {
            throw new IllegalStateException("AWS Catalog storage does not allow migration, Kafka or local connection overrides");
        }
        if (!env.getProperty("bidflow.catalog.aws-images-bucket", "").matches("bidflow-verification-[0-9]{12}-images")) {
            throw new IllegalStateException("AWS Catalog requires the dedicated image bucket");
        }
        if (events) CatalogMskConfiguration.requireEvents(env);
    }

    @Bean
    HikariDataSource catalogAwsDataSource(Environment env) {
        var pool = new HikariDataSource();
        pool.setJdbcUrl(env.getRequiredProperty("spring.datasource.url"));
        pool.setUsername(ROLE);
        pool.setPassword(env.getRequiredProperty("spring.datasource.password"));
        pool.setReadOnly(!env.matchesProfiles("catalog-aws-events"));
        return pool;
    }

    @Bean
    S3ObjectStorage catalogAwsStorage(Environment env) {
        return S3ObjectStorage.forAws(env.getRequiredProperty("bidflow.catalog.aws-images-bucket"), REGION);
    }
}
