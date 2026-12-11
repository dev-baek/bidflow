package com.bidflow.search;

import com.bidflow.event.SearchStateEvent;
import com.bidflow.searchquery.SearchListingsQuery;
import com.bidflow.searchquery.SearchListingsService;
import com.bidflow.searchquery.SearchSort;
import com.bidflow.searchquery.opensearch.OpenSearchProductSearchReader;
import com.bidflow.searchquery.opensearch.OpenSearchTransport;
import com.bidflow.searchquery.web.SearchController;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static com.bidflow.search.SearchStateConsumerTest.PRODUCT;
import static com.bidflow.search.SearchStateConsumerTest.event;
import static com.bidflow.search.SearchStateConsumerTest.visible;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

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
    private static final String SEARCH_PATH = "/api/v1/listings/search";
    private static final String LEGACY_INDEX = "bidflow-products-v1";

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
    @Autowired ObjectMapper mapper;

    @Test
    void importsVersionZeroAndHiddenRowsWithoutTouchingTheServingIndex(@TempDir Path directory) throws Exception {
        var artifact = SearchCandidateImportTest.fixture(directory);
        var output = directory.resolve("candidate");
        var id = UUID.randomUUID();
        var endpoint = URI.create(openSearchUrl());
        var client = RestClient.create(endpoint.toString());
        String servingPath = "/" + SearchIndex.READ + "/_count";
        var servingBefore = client.get().uri(servingPath).retrieve().body(JsonNode.class);
        SearchCandidateImport.run(mapper, endpoint, artifact, output, id);
        String read = "/bidflow-search-candidate-" + id + "-read";
        var hidden = client.get().uri(read + "/_doc/00000000-0000-0000-0000-000000000001").retrieve().body(JsonNode.class);
        assertThat(hidden.path("_version").longValue()).isEqualTo(1);
        assertThat(hidden.path("_source").path("searchable").booleanValue()).isFalse();
        assertThat(hidden.path("_source").path("searchVersion").longValue()).isZero();
        var lookup = new SearchListingsService(OpenSearchProductSearchReader.forProjection(
                SearchIndex.candidate(mapper, endpoint, id)::execute, mapper, read.substring(1)));
        var api = MockMvcBuilders.standaloneSetup(new SearchController(lookup)).build();
        assertCard(callLegacy(api, "", 200), "00000000-0000-0000-0000-000000000002", true);
        assertThat(client.get().uri(servingPath).retrieve().body(JsonNode.class).path("count"))
                .isEqualTo(servingBefore.path("count"));
        assertThat(output.resolve("candidate.json")).exists();
    }

    @Test
    void emptySearchMatchesThePublicContract() {
        var result = http.getForEntity(SEARCH_PATH + "?q=nonexistent", JsonNode.class);
        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(result.getBody().path("items").isArray()).isTrue();
        assertThat(result.getBody().path("items")).isEmpty();
        assertThat(result.getBody().path("nextCursor").isNull()).isTrue();
    }

    @Test
    void scheduledDocumentMovesBetweenFiltersAtTheExactStartWithoutAnotherEvent() {
        var start = Instant.parse("2030-01-01T12:00:00Z");
        var id = UUID.randomUUID().toString();
        index.write(id, 2, Map.ofEntries(Map.entry("productId", id), Map.entry("auctionId", UUID.randomUUID().toString()),
                Map.entry("title", "openingtimefixture"), Map.entry("categoryId", "DIGITAL"), Map.entry("hasThumbnail", false),
                Map.entry("currentPrice", 100), Map.entry("status", "SCHEDULED"), Map.entry("startsAt", start.toString()),
                Map.entry("endsAt", start.plusSeconds(1800).toString()), Map.entry("searchable", true), Map.entry("searchVersion", 1)));
        RestClient.create(openSearchUrl()).post().uri("/" + SearchIndex.READ + "/_refresh").retrieve().toBodilessEntity();

        for (int offset : new int[]{-1, 0, 1}) {
            var reader = OpenSearchProductSearchReader.forProjection(index::execute, mapper, SearchIndex.READ,
                    Clock.fixed(start.plusMillis(offset), ZoneOffset.UTC));
            String expected = offset < 0 ? "SCHEDULED" : "ACTIVE";
            for (var filter : List.of(Optional.<String>empty(), Optional.of("SCHEDULED"), Optional.of("ACTIVE"))) {
                var query = new SearchListingsQuery("openingtimefixture", Optional.empty(), filter, Optional.empty(),
                        Optional.empty(), Optional.empty(), SearchSort.RELEVANCE, 20, Optional.empty());
                var items = reader.search(query).items();
                if (filter.isEmpty() || filter.get().equals(expected)) assertThat(items).singleElement().satisfies(item -> {
                    assertThat(item.productId()).isEqualTo(UUID.fromString(id));
                    assertThat(item.status()).isEqualTo(expected);
                }); else assertThat(items).isEmpty();
            }
        }
    }

    @Test
    void independentSearchMatchesLegacyFiltersSortPaginationAndErrors() throws Exception {
        var os = RestClient.create(openSearchUrl());
        put(os, "/" + LEGACY_INDEX, resource("/products-v1.json"));
        os.post().uri("/_aliases").contentType(MediaType.APPLICATION_JSON)
                .body(resource("/products-aliases.json")).retrieve().toBodilessEntity();
        var legacy = MockMvcBuilders.standaloneSetup(new SearchController(new SearchListingsService(
                new OpenSearchProductSearchReader(OpenSearchTransport.local(HttpClient.newHttpClient(),
                        URI.create(openSearchUrl())), mapper))))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();

        var first = fixtureId(1);
        var second = fixtureId(2);
        seed(os, first, "DIGITAL", "ACTIVE", 100, "2031-01-02T00:00:00Z", true, true);
        seed(os, second, "DIGITAL", "ACTIVE", 100, "2031-01-02T00:00:00Z", false, true);
        seed(os, fixtureId(3), "HOBBY", "ACTIVE", 100, "2031-01-02T00:00:00Z", true, true);
        seed(os, fixtureId(4), "DIGITAL", "ACTIVE", 100, "2031-01-02T00:00:00Z", true, false);
        seed(os, fixtureId(5), "DIGITAL", "SCHEDULED", 100, "2031-01-02T00:00:00Z", true, true);
        seed(os, fixtureId(6), "DIGITAL", "ACTIVE", 110, "2031-01-02T00:00:00Z", true, true);
        seed(os, fixtureId(7), "DIGITAL", "ACTIVE", 100, "2031-01-04T00:00:00Z", true, true);
        os.post().uri("/" + LEGACY_INDEX + "," + SearchIndex.READ + "/_refresh").retrieve().toBodilessEntity();

        String filters = "?q=compatfixture&categoryId=DIGITAL&status=ACTIVE&minPrice=90&maxPrice=100"
                + "&endsBefore=2031-01-03T00:00:00Z";
        for (String sort : List.of("PRICE_ASC", "ENDING_SOON", "RELEVANCE", "PRICE_DESC", "NEWEST")) {
            String query = filters + "&size=1&sort=" + sort;
            var oldFirst = callLegacy(legacy, query, 200);
            var newFirst = callSearch(query, 200);
            assertCard(newFirst, first, true);
            assertThat(newFirst.path("items")).isEqualTo(oldFirst.path("items"));
            assertThat(oldFirst.path("nextCursor").asText()).isNotBlank();
            assertThat(newFirst.path("nextCursor").asText()).isNotBlank();
            assertThat(callSearch(query + "&cursor=" + oldFirst.path("nextCursor").asText(), 400).path("code").asText())
                    .isEqualTo("INVALID_SEARCH_QUERY");
            assertThat(callLegacy(legacy, query + "&cursor=" + newFirst.path("nextCursor").asText(), 400).path("code").asText())
                    .isEqualTo("INVALID_SEARCH_QUERY");

            var oldSecond = callLegacy(legacy, query + "&cursor=" + oldFirst.path("nextCursor").asText(), 200);
            var newSecond = callSearch(query + "&cursor=" + newFirst.path("nextCursor").asText(), 200);
            assertCard(newSecond, second, false);
            assertThat(newSecond.path("items")).isEqualTo(oldSecond.path("items"));
        }
        assertThat(callSearch("?q=nonexistent", 200)).isEqualTo(callLegacy(legacy, "?q=nonexistent", 200));

        for (String query : List.of("?sort=bad", "?size=bad", "?minPrice=100&maxPrice=10", "?cursor=bad", "?endsBefore=bad")) {
            var actual = callSearch(query, 400);
            assertThat(actual).isEqualTo(callLegacy(legacy, query, 400));
            assertThat(actual.path("code").asText()).isEqualTo("INVALID_SEARCH_QUERY");
        }
        var indices = "/" + LEGACY_INDEX + "," + SearchIndex.INDEX + "/_settings";
        put(os, indices, "{\"index.blocks.read\":true}");
        try {
            var actual = callSearch(filters, 503);
            assertThat(actual).isEqualTo(callLegacy(legacy, filters, 503));
            assertThat(actual.path("code").asText()).isEqualTo("SEARCH_UNAVAILABLE");
        } finally {
            put(os, indices, "{\"index.blocks.read\":false}");
        }
    }

    private void seed(RestClient os, String id, String category, String status, long price, String ends,
                      boolean thumbnail, boolean visible) throws Exception {
        var publicState = mapper.createObjectNode().put("productId", id)
                .put("auctionId", "be097c54-09d1-45c9-8fff-56e133071b6a")
                .put("title", "compatfixture").put("categoryId", category).put("status", status)
                .put("currentPrice", price).put("startsAt", "2031-01-01T00:00:00Z").put("endsAt", ends)
                .put("searchable", visible);
        var legacyState = publicState.deepCopy().put("sellerId", "internal-seller");
        if (thumbnail) legacyState.put("thumbnailObjectKey", "internal-key/" + id);
        put(os, "/" + LEGACY_INDEX + "/_doc/" + id, legacyState.toString());
        if (visible) {
            var projection = publicState.put("hasThumbnail", thumbnail).put("searchVersion", 1);
            index.write(id, 2, mapper.convertValue(projection, new TypeReference<Map<String, Object>>() {}));
        } else {
            index.write(id, 2, Map.of("productId", id, "searchVersion", 1, "searchable", false));
        }
    }

    private static void assertCard(JsonNode body, String id, boolean thumbnail) {
        var items = body.path("items");
        assertThat(items.size()).isEqualTo(1);
        var card = items.get(0);
        assertThat(card.path("productId").asText()).isEqualTo(id);
        assertThat(card.path("hasThumbnail").booleanValue()).isEqualTo(thumbnail);
        assertThat(card.propertyStream().map(Map.Entry::getKey)).containsExactlyInAnyOrder(
                "productId", "auctionId", "title", "categoryId", "hasThumbnail", "currentPrice", "status", "endsAt");
    }

    private JsonNode callLegacy(MockMvc legacy, String query, int expectedStatus) throws Exception {
        var response = legacy.perform(get(SEARCH_PATH + query)).andReturn().getResponse();
        assertThat(response.getStatus()).as("legacy request %s", query).isEqualTo(expectedStatus);
        return mapper.readTree(response.getContentAsByteArray());
    }

    private JsonNode callSearch(String query, int expectedStatus) {
        var response = http.getForEntity(SEARCH_PATH + query, JsonNode.class);
        assertThat(response.getStatusCode().value()).as("Search request %s", query).isEqualTo(expectedStatus);
        return response.getBody();
    }

    private static String fixtureId(int sequence) {
        return "f0ca6d75-b41f-4d09-a770-00000000000" + sequence;
    }

    private static String resource(String path) throws Exception {
        try (var stream = SearchProjectionIntegrationTest.class.getResourceAsStream(path)) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void put(RestClient os, String path, String json) {
        os.put().uri(path).contentType(MediaType.APPLICATION_JSON).body(json).retrieve().toBodilessEntity();
    }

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
                .body("""
                        {"query":{"bool":{"filter":[{"term":{"searchable":true}},{"term":{"productId":"%s"}}]}}}
                        """.formatted(PRODUCT))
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
