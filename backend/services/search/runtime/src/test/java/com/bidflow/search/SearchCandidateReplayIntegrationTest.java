package com.bidflow.search;

import static com.bidflow.search.SearchStateConsumerTest.PRODUCT;
import static com.bidflow.search.SearchStateConsumerTest.event;
import static com.bidflow.search.SearchStateConsumerTest.visible;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bidflow.event.SearchStateEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.RecordsToDelete;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

@Tag("integration")
@Testcontainers
class SearchCandidateReplayIntegrationTest {
    @Container static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
    @Container static final GenericContainer<?> SEARCH = new GenericContainer<>("opensearchproject/opensearch:2.19.2")
            .withEnv("discovery.type", "single-node")
            .withEnv("DISABLE_SECURITY_PLUGIN", "true")
            .withEnv("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m")
            .withExposedPorts(9200)
            .waitingFor(Wait.forHttp("/_cluster/health").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)));

    private static final String TOPIC = SearchStateEvent.TOPIC;
    private static final TopicPartition FIRST = new TopicPartition(TOPIC, 0);
    private static final TopicPartition SECOND = new TopicPartition(TOPIC, 1);

    @Test void replaysFromSnapshotAndResumesOnlyFromCompleteRetainedCommits(@TempDir Path directory) throws Exception {
        String brokers = KAFKA.getBootstrapServers();
        var endpoint = URI.create("http://127.0.0.1:" + SEARCH.getMappedPort(9200));
        var json = new ObjectMapper();
        try (var admin = Admin.create(Map.of("bootstrap.servers", brokers));
             var producer = new KafkaProducer<String, String>(Map.of("bootstrap.servers", brokers),
                     new StringSerializer(), new StringSerializer())) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 2, (short) 1))).all().get(10, TimeUnit.SECONDS);
            var topicId = admin.describeTopics(List.of(TOPIC)).allTopicNames().get(5, TimeUnit.SECONDS).get(TOPIC).topicId();
            send(producer, 0, "not JSON before the snapshot");
            send(producer, 1, "not JSON before the snapshot");
            send(producer, 0, visible(3));
            send(producer, 0, visible(3));
            send(producer, 0, visible(2));
            send(producer, 0, event(4));
            send(producer, 0, visible(3));

            Path artifact = SearchCandidateImportTest.fixture(directory);
            Path manifestPath = artifact.resolve("manifest.json");
            var manifest = (ObjectNode) json.readTree(manifestPath.toFile());
            manifest.put("topicId", topicId.toString()).putObject("nextOffsets").put("0", 1).put("1", 1);
            Files.write(manifestPath, json.writeValueAsBytes(manifest));
            UUID id = UUID.randomUUID();
            Path candidate = directory.resolve("candidate");
            SearchCandidateImport.run(json, endpoint, artifact, candidate, id);
            String group = "bidflow-search-candidate-" + id;
            String read = "/" + group + "-read";
            var client = RestClient.create(endpoint.toString());

            assertThatThrownBy(() -> SearchCandidateReplay.run(false, brokers, endpoint, artifact, candidate))
                    .hasMessage("Candidate initialization was not completed");
            SearchCandidateReplay.run(true, brokers, endpoint, artifact, candidate);
            assertCandidateHttp(endpoint, candidate, 200);
            var boundary = new CandidateKafkaBoundary(admin, topicId.toString(), Map.of(0, 1L, 1, 1L));
            assertThat(boundary.inactiveGroupOffsets(group)).containsExactlyInAnyOrderEntriesOf(Map.of(FIRST, 6L, SECOND, 1L));
            assertHidden(client, read, 4);
            assertThatThrownBy(() -> SearchCandidateReplay.run(true, brokers, endpoint, artifact, candidate))
                    .hasMessage("Candidate Kafka group is not fresh");
            assertThat(candidate.resolve(SearchCandidateReplay.READY)).exists();

            send(producer, 0, event(5));
            send(producer, 0, visible(4));
            SearchCandidateReplay.run(false, brokers, endpoint, artifact, candidate);
            assertThat(boundary.inactiveGroupOffsets(group)).containsExactlyInAnyOrderEntriesOf(Map.of(FIRST, 8L, SECOND, 1L));
            assertHidden(client, read, 5);
            var wrong = new CandidateKafkaBoundary(admin, Uuid.randomUuid().toString(), Map.of(0, 1L, 1, 1L));
            assertThatThrownBy(wrong::currentRange).hasMessage("Candidate topic identity or partition set changed");

            // Failure is not auto-skipped: the broker commit stays at the previously verified position.
            send(producer, 0, "not JSON after initialization");
            assertThatThrownBy(() -> SearchCandidateReplay.run(false, brokers, endpoint, artifact, candidate))
                    .hasMessage("invalid search state event");
            assertCandidateHttp(endpoint, candidate, 503);
            assertThat(boundary.inactiveGroupOffsets(group)).containsEntry(FIRST, 8L);
            assertHidden(client, read, 5);

            admin.deleteRecords(Map.of(FIRST, RecordsToDelete.beforeOffset(9))).all().get(5, TimeUnit.SECONDS);
            assertThatThrownBy(() -> SearchCandidateReplay.run(false, brokers, endpoint, artifact, candidate))
                    .hasMessage("Candidate offset outside retained range");
            assertThat(boundary.inactiveGroupOffsets(group)).containsEntry(FIRST, 8L);

            admin.deleteConsumerGroupOffsets(group, Set.of(SECOND)).all().get(5, TimeUnit.SECONDS);
            assertThatThrownBy(() -> SearchCandidateReplay.run(false, brokers, endpoint, artifact, candidate))
                    .hasMessage("Candidate group offsets incomplete");
            var indices = client.get().uri("/_cat/indices?format=json").retrieve().body(JsonNode.class);
            assertThat(indices).extracting(row -> row.path("index").asText())
                    .contains(group + "-v1").doesNotContain(SearchIndex.INDEX, "bidflow-products-v1");
        }
    }

    private static void assertCandidateHttp(URI endpoint, Path candidate, int expectedStatus) {
        try (var context = new SpringApplicationBuilder(SearchApplication.class).profiles("local-candidate")
                .run("--server.port=0", "--bidflow.search.endpoint=" + endpoint, "--bidflow.search.candidate-directory=" + candidate)) {
            assertThat(context.getBeansOfType(KafkaAdmin.class)).isEmpty();
            assertThat(context.getBeansOfType(SearchIndex.class)).isEmpty();
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            String base = "http://127.0.0.1:" + port;
            var http = new TestRestTemplate();
            var response = http.getForEntity(base + "/api/v1/listings/search", JsonNode.class);
            assertThat(response.getStatusCode().value()).isEqualTo(expectedStatus);
            assertThat(http.getForEntity(base + "/actuator/health/readiness", String.class).getStatusCode().value())
                    .isEqualTo(expectedStatus);
            if (expectedStatus == 200) {
                var items = response.getBody().path("items");
                assertThat(items).hasSize(1);
                assertThat(items.get(0).path("title").textValue()).isEqualTo("candidate fixture");
            } else {
                assertThat(response.getBody().path("code").textValue()).isEqualTo("SEARCH_UNAVAILABLE");
            }
        }
    }

    private static void send(KafkaProducer<String, String> producer, int partition, String value) throws Exception {
        producer.send(new ProducerRecord<>(TOPIC, partition, PRODUCT, value)).get(5, TimeUnit.SECONDS);
    }

    private static void assertHidden(RestClient client, String read, long version) {
        var document = client.get().uri(read + "/_doc/" + PRODUCT).retrieve().body(JsonNode.class);
        assertThat(document.path("_version").longValue()).isEqualTo(version + 1);
        assertThat(document.path("_source").path("searchVersion").longValue()).isEqualTo(version);
        assertThat(document.path("_source").path("searchable").booleanValue()).isFalse();
    }
}
