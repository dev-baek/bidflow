package com.bidflow.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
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
