package com.bidflow.searchquery.opensearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bidflow.searchquery.InvalidSearchQueryException;
import com.bidflow.searchquery.SearchListingsQuery;
import com.bidflow.searchquery.SearchSort;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class OpenSearchProductSearchReaderTest {
    @Test
    void returnsElapsedScheduledDocumentsAsActiveAndQueriesBothCandidates() {
        var body = new AtomicReference<String>();
        OpenSearchTransport transport = (method, path, query) -> {
            body.set(query);
            return new OpenSearchTransport.Response(200, """
                    {"hits":{"hits":[{"_source":{"productId":"f0ca6d75-b41f-4d09-a770-000000000001",
                    "title":"camera","categoryId":"DIGITAL","currentPrice":100,"status":"SCHEDULED",
                    "startsAt":"2000-01-01T12:00:00Z","endsAt":"2099-01-01T12:30:00Z"}}]}}
                    """);
        };
        var reader = new OpenSearchProductSearchReader(transport, new ObjectMapper(),
                Clock.fixed(Instant.parse("2000-01-01T12:00:00Z"), ZoneOffset.UTC));
        var query = new SearchListingsQuery("", Optional.empty(), Optional.of("ACTIVE"), Optional.empty(),
                Optional.empty(), Optional.empty(), SearchSort.RELEVANCE, 20, Optional.empty());
        assertThat(reader.search(query).items()).singleElement().satisfies(item -> assertThat(item.status()).isEqualTo("ACTIVE"));
        assertThat(body.get()).contains("\"status\":\"ACTIVE\"", "\"status\":\"SCHEDULED\"", "\"startsAt\":{\"lte\"");
    }

    @Test
    void doesNotAcceptCursorsFromAnotherReadAlias() {
        var mapper = new ObjectMapper();
        OpenSearchTransport transport = (method, path, body) -> new OpenSearchTransport.Response(200, """
                {"hits":{"hits":[{"_source":{"productId":"f0ca6d75-b41f-4d09-a770-000000000001",
                "title":"camera","categoryId":"DIGITAL","currentPrice":100,"hasThumbnail":true,
                "status":"ACTIVE","endsAt":"2030-01-01T12:30:00Z"},"sort":[2.5,"f0ca6d75-b41f-4d09-a770-000000000001"]}]}}
                """);
        var legacy = new OpenSearchProductSearchReader(transport, mapper);
        var first = OpenSearchProductSearchReader.forProjection(transport, mapper, "candidate-one-read");
        var second = OpenSearchProductSearchReader.forProjection(transport, mapper, "candidate-two-read");
        var readers = List.of(legacy, first, second);
        for (var writer : readers) {
            String cursor = writer.search(withCursor(null)).nextCursor().orElseThrow();
            for (var reader : readers) {
                if (writer == reader) assertThat(reader.search(withCursor(cursor)).items()).hasSize(1);
                else assertThatThrownBy(() -> reader.search(withCursor(cursor))).isInstanceOf(InvalidSearchQueryException.class);
            }
        }
    }

    private static SearchListingsQuery withCursor(String cursor) {
        return new SearchListingsQuery("", Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), SearchSort.RELEVANCE, 1, Optional.ofNullable(cursor));
    }
    @Test
    void projectionReadsThePublicThumbnailFlagWithoutRequestingTheObjectKey() {
        var reader = OpenSearchProductSearchReader.forProjection((method, path, body) -> {
            assertThat(method).isEqualTo("POST");
            assertThat(path).isEqualTo("/bidflow-search-read/_search");
            assertThat(body).contains("\"hasThumbnail\"").doesNotContain("thumbnailObjectKey", "sellerId");
            return new OpenSearchTransport.Response(200, """
                    {"hits":{"hits":[{"_source":{
                        "productId":"f0ca6d75-b41f-4d09-a770-000000000001",
                        "auctionId":"be097c54-09d1-45c9-8fff-56e133071b6a",
                        "title":"카메라","categoryId":"DIGITAL","hasThumbnail":true,"currentPrice":100,
                        "status":"ACTIVE","endsAt":"2030-01-01T12:30:00Z"
                    }}]}}
                    """);
        }, new ObjectMapper(), "bidflow-search-read");

        assertThat(reader.search(emptyQuery()).items()).singleElement().satisfies(item ->
                assertThat(item.hasThumbnail()).isTrue());
    }

    @Test
    void readsAuctionIdsWithoutDroppingLegacyDocuments() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        UUID auctionId = UUID.randomUUID();
        var current = mapper.createObjectNode().put("productId", UUID.randomUUID().toString())
                .put("title", "카메라").put("categoryId", "DIGITAL").putNull("thumbnailObjectKey")
                .put("currentPrice", 10_000).put("status", "ACTIVE").put("endsAt", "2030-01-01T12:30:00Z");
        var legacy = current.deepCopy().put("productId", UUID.randomUUID().toString());
        current.put("auctionId", auctionId.toString());
        var root = mapper.createObjectNode();
        var hits = root.putObject("hits").putArray("hits");
        hits.addObject().set("_source", current);
        hits.addObject().set("_source", legacy);
        byte[] response = mapper.writeValueAsBytes(root);
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/bidflow-products-read/_search", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) { body.write(response); }
        });
        server.start();
        try {
            var transport = OpenSearchTransport.local(HttpClient.newHttpClient(), URI.create("http://localhost:" + server.getAddress().getPort()));
            var reader = new OpenSearchProductSearchReader(transport, mapper);
            var page = reader.search(emptyQuery());

            assertThat(requestBody.get()).contains("\"auctionId\"");
            assertThat(page.items()).extracting("auctionId").containsExactly(auctionId, null);
        } finally {
            server.stop(0);
        }
    }

    private static SearchListingsQuery emptyQuery() {
        return new SearchListingsQuery("", Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), SearchSort.RELEVANCE, 20, Optional.empty());
    }
}
