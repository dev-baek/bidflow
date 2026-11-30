package com.bidflow.search;

import com.bidflow.event.SearchStateEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.MediaType;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static com.bidflow.search.SearchStateConsumerTest.PRODUCT;
import static com.bidflow.search.SearchStateConsumerTest.event;
import static com.bidflow.search.SearchStateConsumerTest.visible;
import static org.assertj.core.api.Assertions.assertThat;

@Tag("integration")
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SearchProjectionIntegrationTest {
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
    @Container
    static final GenericContainer<?> OPENSEARCH = new GenericContainer<>("opensearchproject/opensearch:2.19.2")
            .withEnv("discovery.type", "single-node")
            .withEnv("DISABLE_SECURITY_PLUGIN", "true")
            .withEnv("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m")
            .withExposedPorts(9200)
            .waitingFor(Wait.forHttp("/_cluster/health").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)));
    private static final TopicPartition PARTITION = new TopicPartition(SearchStateEvent.TOPIC, 0);
    private static final String GROUP = "search-service-v1";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(PARTITION.topic(), 1, (short) 1))).all().get(10, TimeUnit.SECONDS);
        }
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("bidflow.search.endpoint", SearchProjectionIntegrationTest::openSearchUrl);
    }

    @Autowired KafkaTemplate<String, String> producer;
    @Autowired Admin admin;
    @Autowired SearchIndex index;
    @Autowired TestRestTemplate http;
    @Autowired KafkaListenerEndpointRegistry listeners;

    @Test
    void replaysUncommittedWritePreservesHiddenVersionAndDoesNotCommitFailures() throws Exception {
        var listener = listeners.getListenerContainer(SearchStateConsumer.LISTENER);
        await(() -> ready() == 200);
        listener.stop();
        await(() -> !listener.isRunning() && ready() == 503);
        assertThat(http.getForEntity("/actuator/health/liveness", String.class).getStatusCode().value()).isEqualTo(200);

        // Model a crash after OpenSearch accepted the write but before Kafka received its commit.
        var mapper = new ObjectMapper();
        new SearchStateConsumer(mapper, Clock.systemUTC(), index)
                .consume(SearchStateConsumerTest.record(PRODUCT, visible(1)));
        assertThat(committed()).isZero();
        send(PRODUCT, visible(1));
        send(PRODUCT, visible(3));
        send(PRODUCT, visible(3));
        send(PRODUCT, visible(2));
        send(PRODUCT, event(4));
        send(PRODUCT, visible(3));
        listener.start();
        await(() -> committed() == 6);

        var os = RestClient.create(openSearchUrl());
        var source = os.get().uri("/" + SearchIndex.READ + "/_doc/" + PRODUCT).retrieve().body(JsonNode.class);
        assertThat(source.path("_version").asLong()).isEqualTo(5);
        assertThat(source.path("_source")).isEqualTo(mapper.readTree(event(4)).path("payload"));
        os.post().uri("/" + SearchIndex.READ + "/_refresh").retrieve().toBodilessEntity();
        var found = os.post().uri("/" + SearchIndex.READ + "/_count")
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"query\":{\"term\":{\"searchable\":true}}}")
                .retrieve().body(JsonNode.class);
        assertThat(found.path("count").asInt()).isZero();

        blockWrites(os, true);
        send(PRODUCT, event(5));
        await(() -> !listener.isRunning() && ready() == 503);
        assertThat(committed()).isEqualTo(6);
        assertThat(os.get().uri("/" + SearchIndex.READ + "/_doc/" + PRODUCT).retrieve().body(JsonNode.class)
                .path("_source").path("searchVersion").asLong()).isEqualTo(4);

        blockWrites(os, false);
        listener.start();
        await(() -> committed() == 7);
        send("wrong-key", event(6));
        send(PRODUCT, event(7));
        await(() -> !listener.isRunning() && ready() == 503);
        assertThat(committed()).isEqualTo(7);
        assertThat(os.get().uri("/" + SearchIndex.READ + "/_doc/" + PRODUCT).retrieve().body(JsonNode.class)
                .path("_source").path("searchVersion").asLong()).isEqualTo(5);
    }

    private static void blockWrites(RestClient os, boolean blocked) {
        os.put().uri("/" + SearchIndex.INDEX + "/_settings")
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"index.blocks.write\":" + blocked + "}").retrieve().toBodilessEntity();
    }

    private int ready() {
        return http.getForEntity("/actuator/health/readiness", String.class).getStatusCode().value();
    }

    private long committed() {
        try {
            var offsets = admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
            return offsets.get(PARTITION) == null ? 0 : offsets.get(PARTITION).offset();
        } catch (Exception failure) {
            throw new AssertionError("Cannot read committed offsets", failure);
        }
    }

    private void send(String key, String value) throws Exception {
        producer.send(new ProducerRecord<>(PARTITION.topic(), PARTITION.partition(), key, value)).get(5, TimeUnit.SECONDS);
    }

    private static String openSearchUrl() {
        return URI.create("http://" + OPENSEARCH.getHost() + ":" + OPENSEARCH.getMappedPort(9200)).toString();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) throw new AssertionError("Search condition not met before timeout");
            Thread.sleep(150);
        }
    }
}
