package com.bidflow.search;

import com.bidflow.event.SearchStateEvent;
import com.bidflow.searchquery.SearchListingsService;
import com.bidflow.searchquery.opensearch.OpenSearchProductSearchReader;
import com.bidflow.searchquery.web.SearchController;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.DescribeTopicsOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.listener.CommonContainerStoppingErrorHandler;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;

@SpringBootApplication
@Import(SearchController.class)
public class SearchApplication {
    public static void main(String[] args) {
        var application = new SpringApplication(SearchApplication.class);
        application.addInitializers(context -> {
            if (context.getEnvironment().matchesProfiles("verification", "search-aws", "msk")) {
                AwsSearchConfiguration.requireMsk(context.getEnvironment());
            }
        });
        application.run(args);
    }

    @Bean
    @Profile("!local-candidate & !search-aws")
    SearchIndex searchIndex(ObjectMapper mapper, @Value("${bidflow.search.endpoint}") URI endpoint) {
        return new SearchIndex(mapper, endpoint);
    }

    @Bean
    @Profile("!local-candidate")
    SearchStateConsumer searchStateConsumer(ObjectMapper mapper, SearchIndex index, Clock searchConsumerClock) {
        return new SearchStateConsumer(mapper, searchConsumerClock, index);
    }

    @Bean
    @Profile("!local-candidate")
    Clock searchConsumerClock(Environment env) {
        if (!env.acceptsProfiles(Profiles.of("local-split-e2e"))) return Clock.systemUTC();
        if (!"127.0.0.1".equals(env.getProperty("server.address"))) {
            throw new IllegalStateException("The split journey clock requires loopback binding");
        }
        return Clock.fixed(Instant.parse(env.getRequiredProperty("bidflow.search.e2e-clock")), ZoneOffset.UTC);
    }

    @Bean
    @Profile("!local-candidate")
    SearchListingsService searchListingsService(ObjectMapper mapper, SearchIndex index, Clock searchConsumerClock) {
        return new SearchListingsService(OpenSearchProductSearchReader.forProjection(index::execute, mapper, SearchIndex.READ, searchConsumerClock));
    }

    @Bean
    @Profile("!local-candidate")
    CommonContainerStoppingErrorHandler searchConsumerErrorHandler() {
        return new CommonContainerStoppingErrorHandler();
    }

    @Bean(destroyMethod = "close")
    @Profile("!local-candidate")
    Admin searchKafkaAdmin(KafkaAdmin kafkaAdmin) {
        return Admin.create(kafkaAdmin.getConfigurationProperties());
    }

    @Bean
    @Profile("!local-candidate")
    HealthIndicator searchDependencies(KafkaListenerEndpointRegistry registry, Admin kafka, SearchIndex index) {
        return () -> {
            var listener = registry.getListenerContainer(SearchStateConsumer.LISTENER);
            if (listener == null || !listener.isRunning() || listener.getAssignedPartitions() == null
                    || listener.getAssignedPartitions().isEmpty()) return Health.down().build();
            try {
                kafka.describeTopics(List.of(SearchStateEvent.TOPIC), new DescribeTopicsOptions().timeoutMs(2_000))
                        .allTopicNames().get(2, TimeUnit.SECONDS);
                return index.aliasesReady() ? Health.up().build() : Health.down().build();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return Health.down().build();
            } catch (Exception ignored) {
                return Health.down().build();
            }
        };
    }
}
