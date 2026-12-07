package com.bidflow.runtime;

import com.bidflow.adapters.messaging.MskEventConnections;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@Profile("msk")
class MskKafkaConfiguration {
    @Bean
    KafkaConnectionDetails mskConnectionDetails(@Value("${BIDFLOW_MSK_BOOTSTRAP_SERVERS:}") String bootstrapServers,
                                                KafkaProperties kafka, Environment env) {
        if (env.matchesProfiles("catalog-aws-events")) {
            var servers = MskEventConnections.brokers(bootstrapServers);
            if (kafka.getAdmin().isAutoCreate() || Boolean.FALSE.equals(kafka.getListener().isAutoStartup())) {
                throw new IllegalStateException("Auction requires a running listener and operator-managed Kafka topics");
            }
            MskEventConnections.requireIamClients(kafka.buildProducerProperties(null), kafka.buildConsumerProperties(null),
                    kafka.buildAdminProperties(null));
            return () -> servers;
        }
        var brokers = Arrays.stream(bootstrapServers.split(",", -1)).map(String::strip).toList();
        if (brokers.stream().anyMatch(String::isEmpty)) {
            throw new IllegalArgumentException("MSK requires BIDFLOW_MSK_BOOTSTRAP_SERVERS with no empty entries.");
        }
        return () -> brokers;
    }
}
