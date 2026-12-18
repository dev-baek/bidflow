package com.bidflow.catalog;

import com.bidflow.adapters.storage.S3ObjectStorage;
import com.bidflow.adapters.storage.S3ObjectStorageSettings;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.List;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(excludeName = {"org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
        "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration"})
@EnableScheduling
public class CatalogApplication {
    private static final String LOOPBACK = "127\\.0\\.0\\.1:([0-9]{1,5})";

    public static void main(String[] args) {
        var app = application();
        app.addInitializers(context -> requireExecutableProfile(context.getEnvironment()));
        app.run(args);
    }

    static void requireExecutableProfile(Environment env) {
        if (!env.matchesProfiles("catalog-aws")) {
            throw new IllegalStateException("Catalog executable requires the authenticated private service profile");
        }
    }

    static SpringApplication application() {
        var app = new SpringApplication(CatalogApplication.class);
        app.addInitializers(context -> {
            Environment env = context.getEnvironment();
            if (env.matchesProfiles("catalog-aws", "catalog-aws-events")) CatalogAwsStorageConfiguration.requireAws(env);
            else requireLocal(env);
        });
        return app;
    }

    static void requireLocal(Environment env) {
        if (!env.acceptsProfiles(Profiles.of("local-catalog & !verification & !msk"))
                || !"127.0.0.1".equals(env.getProperty("server.address"))
                || !localEndpoint(env, "spring.datasource.url", "jdbc:postgresql://" + LOOPBACK + "/bidflow_catalog")
                || !localEndpoint(env, "spring.kafka.bootstrap-servers", LOOPBACK)
                || !localEndpoint(env, "bidflow.catalog.storage.endpoint", "http://" + LOOPBACK)) {
            throw new IllegalStateException("Catalog requires local-catalog and loopback Catalog DB, Kafka and storage");
        }
        // Flyway must migrate the Catalog datasource, and the producer must use the checked broker address.
        if (List.of("spring.flyway.url", "spring.flyway.user", "spring.datasource.jndi-name", "spring.datasource.hikari.jdbc-url",
                "spring.kafka.producer.bootstrap-servers", "spring.kafka.properties.bootstrap.servers",
                "spring.kafka.producer.properties.bootstrap.servers", "spring.kafka.consumer.bootstrap-servers",
                "spring.kafka.consumer.properties.bootstrap.servers", "management.server.port")
                .stream().anyMatch(env::containsProperty)) {
            throw new IllegalStateException("Catalog does not support connection overrides");
        }
        if (!"classpath:db/catalog".equals(env.getProperty("spring.flyway.locations", "classpath:db/catalog"))) {
            throw new IllegalStateException("Catalog requires its own migrations");
        }
        if (env.matchesProfiles("catalog-cutover & !catalog-creation")) {
            throw new IllegalStateException("Catalog cutover requires catalog-creation");
        }
    }

    private static boolean localEndpoint(Environment env, String key, String format) {
        var match = Pattern.compile(format).matcher(env.getProperty(key, ""));
        if (!match.matches()) return false;
        int port = Integer.parseInt(match.group(1));
        return port > 0 && port <= 65_535;
    }

    @Bean
    @Profile("!catalog-aws")
    S3ObjectStorage catalogStorage(@Value("${bidflow.catalog.storage.endpoint}") URI endpoint,
                                         @Value("${bidflow.catalog.storage.bucket}") String bucket,
                                         @Value("${bidflow.catalog.storage.access-key}") String access,
                                         @Value("${bidflow.catalog.storage.secret-key}") String secret) {
        return new S3ObjectStorage(new S3ObjectStorageSettings(endpoint, bucket, access, secret, "us-east-1"));
    }

    @Bean JdbcCatalogReceiptStore catalogReceiptStore(DataSource db, ObjectMapper mapper) {
        return new JdbcCatalogReceiptStore(db, mapper);
    }

    @Bean CatalogReceiptService catalogReceipts(JdbcCatalogReceiptStore store, S3ObjectStorage storage) {
        return new CatalogReceiptService(store, storage);
    }

    @Bean JdbcCatalogImages catalogImages(DataSource db, S3ObjectStorage storage) {
        return new JdbcCatalogImages(db, storage);
    }
}
