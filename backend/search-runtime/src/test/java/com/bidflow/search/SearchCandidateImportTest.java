package com.bidflow.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.kafka.common.Uuid;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SearchCandidateImportTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000453");
    private static final String PREFIX = "bidflow-search-candidate-" + ID;
    private static final String PRODUCT = "00000000-0000-0000-0000-000000000001";
    @TempDir Path directory;

    @Test void onlyPublishesReceiptAfterEveryCandidateWriteAndRefresh() throws Exception {
        var artifact = fixture(directory);
        var output = directory.resolve("output");
        try (var target = new Target(201)) {
            SearchCandidateImport.run(JSON, target.endpoint(), artifact, output, ID);
            var receipt = JSON.readTree(output.resolve("candidate.json").toFile());
            assertThat(receipt.path("candidateId").asText()).isEqualTo(ID.toString());
            assertThat(receipt.path("nextOffsets").path("0").longValue()).isEqualTo(7);
            assertThat(receipt.path("rowCount").longValue()).isEqualTo(2);
            assertThat(receipt.path("snapshotSha256").textValue()).isEqualTo(
                    JSON.readTree(artifact.resolve("manifest.json").toFile()).path("sha256").textValue());
            assertThat(target.requests).hasSize(6);
            assertThat(target.requests.get(0)).isEqualTo("PUT /" + PREFIX + "-v1");
            assertThat(target.requests.get(2)).isEqualTo("PUT /" + PREFIX + "-write/_doc/" + PRODUCT
                    + "?require_alias=true&version_type=external&version=1");
            assertThat(target.requests.get(4)).isEqualTo("POST /" + PREFIX + "-v1/_refresh");
            assertThat(target.creation.path("mappings").path("dynamic").textValue()).isEqualTo("strict");
            assertThat(target.creation.path("aliases").properties()).extracting(java.util.Map.Entry::getKey)
                    .containsExactlyInAnyOrder(PREFIX + "-read", PREFIX + "-write");
        }
    }

    @Test void refusesAnInvalidArtifactBeforeSendingAnyWrite() throws Exception {
        var artifact = fixture(directory);
        Files.writeString(artifact.resolve("snapshot.ndjson"), "modified");
        var output = directory.resolve("output");
        try (var target = new Target(201)) {
            assertThatThrownBy(() -> SearchCandidateImport.run(JSON, target.endpoint(), artifact, output, ID))
                    .isInstanceOf(IOException.class);
            assertThat(target.requests).isEmpty();
            assertThat(output).doesNotExist();
        }
    }

    @Test void existingCandidateAndPartialWritesNeverProduceAReceipt() throws Exception {
        var artifact = fixture(directory);
        for (int status : List.of(400, 409)) {
            var output = directory.resolve("output-" + status);
            try (var target = new Target(status)) {
                assertThatThrownBy(() -> SearchCandidateImport.run(JSON, target.endpoint(), artifact, output, ID))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(output.resolve("candidate.json")).doesNotExist();
                assertThat(target.requests).hasSize(status == 400 ? 1 : 4);
            }
        }
    }

    @Test void failedRefreshAlsoLeavesTheCandidateUnusable() throws Exception {
        var artifact = fixture(directory);
        var output = directory.resolve("output");
        try (var target = new Target(503)) {
            assertThatThrownBy(() -> SearchCandidateImport.run(JSON, target.endpoint(), artifact, output, ID))
                    .hasMessage("Search candidate refresh or alias check failed");
            assertThat(output.resolve("candidate.json")).doesNotExist();
        }
    }

    static Path fixture(Path directory) throws Exception {
        var artifact = Files.createDirectory(directory.resolve("artifact"));
        var rows = """
                {"productId":"%s","searchVersion":0,"searchable":false}
                {"productId":"00000000-0000-0000-0000-000000000002","searchVersion":4,"searchable":true,"auctionId":"00000000-0000-0000-0000-000000000003","title":"candidate fixture","categoryId":"DIGITAL","hasThumbnail":true,"currentPrice":300,"status":"ACTIVE","startsAt":"2030-01-01T12:00:00Z","endsAt":"2030-01-01T12:30:00Z"}
                """.formatted(PRODUCT).getBytes(StandardCharsets.UTF_8);
        Files.write(artifact.resolve("snapshot.ndjson"), rows);
        var manifest = JSON.createObjectNode().put("schemaVersion", 1).put("topic", "search-state-event")
                .put("topicId", Uuid.randomUuid().toString()).put("rowCount", 2)
                .put("sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rows)));
        manifest.putObject("nextOffsets").put("0", 7);
        Files.write(artifact.resolve("manifest.json"), JSON.writeValueAsBytes(manifest));
        return artifact;
    }

    private static final class Target implements AutoCloseable {
        final List<String> requests = new CopyOnWriteArrayList<>();
        final HttpServer server;
        volatile JsonNode creation;

        Target(int status) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                    String path = exchange.getRequestURI().getPath();
                    byte[] input = exchange.getRequestBody().readAllBytes();
                    int code = 200;
                    String body = "{}";
                    if (path.equals("/" + PREFIX + "-v1")) {
                        creation = JSON.readTree(input);
                        if (status == 400) { code = 400; body = "{\"error\":{\"type\":\"resource_already_exists_exception\"}}"; }
                    } else if (path.startsWith("/_alias/")) {
                        body = "{\"%s-v1\":{\"aliases\":{\"%s-read\":{},\"%s-write\":{\"is_write_index\":true}}}}"
                                .formatted(PREFIX, PREFIX, PREFIX);
                    } else if (path.contains("/_doc/")) {
                        if (status == 409 && !path.endsWith(PRODUCT)) {
                            code = 409;
                            body = "{\"error\":{\"type\":\"version_conflict_engine_exception\"}}";
                        }
                    } else if (path.endsWith("/_refresh")) {
                        body = "{\"_shards\":{\"failed\":" + (status == 503 ? 1 : 0) + "}}";
                    } else {
                        code = 400;
                    }
                    byte[] response = body.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(code, response.length);
                    exchange.getResponseBody().write(response);
                }
            });
            server.start();
        }

        URI endpoint() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }
        @Override public void close() { server.stop(0); }
    }
}
