package com.bidflow.catalog;

import com.bidflow.adapters.messaging.MskEventConnections;
import java.util.List;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@Profile("catalog-aws-events")
class CatalogMskConfiguration {
    static List<String> requireEvents(Environment env) {
        if (!env.matchesProfiles("verification & catalog-aws & catalog-aws-events & msk")
                || !env.getProperty("spring.autoconfigure.exclude", "").isBlank()) {
            throw new IllegalStateException("Catalog events require the explicit managed Kafka mode");
        }
        var brokers = MskEventConnections.brokers(env.getProperty("BIDFLOW_MSK_BOOTSTRAP_SERVERS", ""));
        var kafka = Binder.get(env).bind("spring.kafka", Bindable.of(KafkaProperties.class)).orElseGet(KafkaProperties::new);
        if (kafka.getAdmin().isAutoCreate() || Boolean.FALSE.equals(kafka.getListener().isAutoStartup())) {
            throw new IllegalStateException("Catalog requires a running listener and operator-managed Kafka topics");
        }
        MskEventConnections.requireIamClients(kafka.buildProducerProperties(null), kafka.buildConsumerProperties(null),
                kafka.buildAdminProperties(null));
        return brokers;
    }

    @Bean
    KafkaConnectionDetails catalogMskConnectionDetails(Environment env) {
        var brokers = requireEvents(env);
        return () -> brokers;
    }
}
