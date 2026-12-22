package com.bidflow.search;

import com.bidflow.searchquery.opensearch.OpenSearchTransport.Response;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchIndexTest {
    private HttpServer server;
    private SearchIndex index;
    private final AtomicInteger requests = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        index = new SearchIndex(new ObjectMapper(), URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void staleWriteOnlySucceedsForVerifiedVersionConflict() {
        respond(409, "version_conflict_engine_exception");
        write();
        assertThat(requests.get()).isEqualTo(1);
    }

    @Test
    void otherConflictFailsWithoutRetry() {
        respond(409, "some_other_conflict");
        assertThatThrownBy(this::write).hasMessage("Search index rejected document (HTTP 409)");
        assertThat(requests.get()).isEqualTo(1);
    }

    @Test
    void transientFailureStopsAfterThreeAttempts() {
        respond(503, "unavailable_shards_exception");
        assertThatThrownBy(this::write).hasMessage("Search index write retries exhausted");
        assertThat(requests.get()).isEqualTo(3);
    }

    @Test
    void managedStartupReadsPreprovisionedAliasesAndNeverCreatesAnIndex() throws Exception {
        var calls = new ArrayList<String>();
        var ready = new Response(200, """
                {"bidflow-search-v1":{"aliases":{"bidflow-search-read":{},"bidflow-search-write":{"is_write_index":true}}}}
                """);
        var target = SearchIndex.managed(new ObjectMapper(), (method, path, document) -> {
            calls.add(method + " " + path);
            return ready;
        });
        target.provision();
        assertThat(calls).containsExactly("GET /_alias/bidflow-search-read,bidflow-search-write");

        for (var missing : List.of(new Response(404, "internal response"), new Response(200, "{}"),
                new Response(200, ready.body().replace("true", "\"true\"")), new Response(200, "private-response-marker"))) {
            var absent = SearchIndex.managed(new ObjectMapper(), (method, path, document) -> {
                assertThat(method).isEqualTo("GET");
                return missing;
            });
            assertThatThrownBy(absent::provision).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Managed Search aliases are not ready").hasNoCause();
        }
    }

    @Test
    void managedReplayDoesNotAcceptAnUnclassifiedConflict() {
        String versioned = "/bidflow-search-write/_doc/" + SearchStateConsumerTest.PRODUCT
                + "?require_alias=true&version_type=external&version=5";
        for (String type : List.of("version_conflict_engine_exception", "unexpected")) {
            var target = SearchIndex.managed(new ObjectMapper(), (method, path, body) -> {
                assertThat(method).isEqualTo("PUT");
                assertThat(path).isEqualTo(versioned);
                return new Response(409, "{\"error\":{\"type\":\"" + type + "\",\"reason\":\"private detail\"}}");
            });
            var document = Map.<String, Object>of("searchable", false);
            if (type.equals("unexpected")) {
                assertThatThrownBy(() -> target.write(SearchStateConsumerTest.PRODUCT, 5, document))
                        .hasMessage("Search index rejected document (HTTP 409)").hasNoCause();
            } else target.write(SearchStateConsumerTest.PRODUCT, 5, document);
        }
    }

    private void write() {
        index.write(SearchStateConsumerTest.PRODUCT, 5, Map.of("searchable", false));
    }

    private void respond(int status, String type) {
        server.createContext("/bidflow-search-write/_doc/" + SearchStateConsumerTest.PRODUCT, exchange -> {
            try (exchange) {
                byte[] body = ("{\"error\":{\"type\":\"" + type + "\"}}").getBytes(StandardCharsets.UTF_8);
                if (!"PUT".equals(exchange.getRequestMethod()) ||
                        !"require_alias=true&version_type=external&version=5".equals(exchange.getRequestURI().getQuery())) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                exchange.getRequestBody().readAllBytes();
                requests.incrementAndGet();
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
    }
}
