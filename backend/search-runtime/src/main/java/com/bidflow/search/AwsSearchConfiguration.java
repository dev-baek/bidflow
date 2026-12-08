package com.bidflow.search;

import com.bidflow.event.MskEventConnections;
import com.bidflow.searchquery.opensearch.AwsOpenSearchTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.kafka.listener.ContainerProperties;

@Configuration(proxyBeanMethods = false)
@Profile("search-aws")
class AwsSearchConfiguration {
    static List<String> requireMsk(Environment env) {
        if (!env.matchesProfiles("verification & search-aws & msk")
                || env.matchesProfiles("local", "local-candidate", "local-split-e2e", "local-catalog", "e2e")
                || !env.getProperty("spring.autoconfigure.exclude", "").isBlank()) {
            throw new IllegalStateException("Managed Search requires the verification and MSK profiles without local overrides");
        }
        if (List.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN", "AWS_PROFILE",
                "AWS_SHARED_CREDENTIALS_FILE", "AWS_CONFIG_FILE", "AWS_WEB_IDENTITY_TOKEN_FILE",
                "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "AWS_CONTAINER_CREDENTIALS_FULL_URI",
                "AWS_EC2_METADATA_SERVICE_ENDPOINT", "aws.accessKeyId", "aws.secretAccessKey",
                "aws.sessionToken", "aws.profile", "aws.ec2MetadataServiceEndpoint").stream().anyMatch(env::containsProperty)) {
            throw new IllegalStateException("Managed Search does not allow AWS credential overrides");
        }
        var brokers = MskEventConnections.brokers(env.getProperty("BIDFLOW_MSK_BOOTSTRAP_SERVERS", ""));
        var kafka = Binder.get(env).bind("spring.kafka", Bindable.of(KafkaProperties.class)).orElseGet(KafkaProperties::new);
        var consumer = kafka.buildConsumerProperties(null);
        if (kafka.getAdmin().isAutoCreate() || Boolean.FALSE.equals(kafka.getListener().isAutoStartup())
                || kafka.getListener().getAckMode() != ContainerProperties.AckMode.RECORD
                || !"search-service-v1".equals(consumer.get("group.id")) || !"earliest".equals(consumer.get("auto.offset.reset"))
                || kafka.getProducer().getTransactionIdPrefix() != null
                || env.getProperty("spring.kafka.retry.topic.enabled", Boolean.class, false)) {
            throw new IllegalStateException("Managed Search requires its fixed replay group, record acknowledgments and operator-managed Kafka topics");
        }
        MskEventConnections.requireIamClients(consumer, kafka.buildAdminProperties(null));
        return brokers;
    }

    @Bean
    KafkaConnectionDetails searchMskConnectionDetails(Environment env) {
        var brokers = requireMsk(env);
        return () -> brokers;
    }

    @Bean
    AwsOpenSearchTransport managedSearchTransport(@Value("${BIDFLOW_SEARCH_AWS_ENDPOINT:}") String endpoint,
                                                   @Value("${BIDFLOW_SEARCH_AWS_REGION:}") String region) {
        return AwsOpenSearchTransport.forProjection(endpoint, region, SearchIndex.READ, SearchIndex.WRITE);
    }

    @Bean
    SearchIndex managedSearchIndex(ObjectMapper mapper, AwsOpenSearchTransport transport) {
        return SearchIndex.managed(mapper, transport);
    }
}
