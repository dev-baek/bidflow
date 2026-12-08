package com.bidflow.search;

import com.bidflow.searchquery.opensearch.OpenSearchTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

class SearchIndex implements SearchStateConsumer.IndexWriter {
    static final String INDEX = "bidflow-search-v1";
    static final String READ = "bidflow-search-read";
    static final String WRITE = "bidflow-search-write";
    private static final int MAX_ATTEMPTS = 3;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(3);
    private final ObjectMapper mapper;
    private final Names names;
    private final IndexTransport transport;
    private final boolean provisionLocally;

    SearchIndex(ObjectMapper mapper, URI endpoint) {
        this(mapper, new Names(INDEX, READ, WRITE), localTransport(endpoint, false), true);
    }

    private SearchIndex(ObjectMapper mapper, Names names, IndexTransport transport, boolean provisionLocally) {
        this.mapper = mapper;
        this.names = names;
        this.transport = transport;
        this.provisionLocally = provisionLocally;
    }

    static SearchIndex candidate(ObjectMapper mapper, URI endpoint, UUID id) {
        String prefix = "bidflow-search-candidate-" + id;
        return new SearchIndex(mapper, new Names(prefix + "-v1", prefix + "-read", prefix + "-write"),
                localTransport(endpoint, true), true);
    }

    static SearchIndex managed(ObjectMapper mapper, OpenSearchTransport transport) {
        return new SearchIndex(mapper, new Names(INDEX, READ, WRITE),
                (method, path, body, timeout) -> transport.execute(method, path, body), false);
    }

    String readAlias() { return names.read(); }

    @PostConstruct
    void provision() throws IOException, InterruptedException {
        if (!provisionLocally) {
            if (!aliasesReady()) throw new IllegalStateException("Managed Search aliases are not ready");
            return;
        }
        var response = createIndex();
        if (!(response.successful() || (response.status() == 400
                && errorType(response.body()).equals("resource_already_exists_exception"))) || !aliasesReady()) {
            throw new IllegalStateException("Search index or aliases could not be initialized");
        }
    }

    void provisionNewCandidate() throws IOException, InterruptedException {
        if (names.index().equals(INDEX) || !createIndex().successful() || !aliasesReady()) {
            throw new IllegalStateException("New Search candidate could not be initialized");
        }
    }

    private OpenSearchTransport.Response createIndex() throws IOException, InterruptedException {
        try (var resource = SearchIndex.class.getResourceAsStream("/search-index.json")) {
            var definition = (ObjectNode) mapper.readTree(resource);
            var aliases = definition.putObject("aliases");
            aliases.putObject(names.read());
            aliases.putObject(names.write()).put("is_write_index", true);
            return request("PUT", "/" + names.index(), definition.toString(), Duration.ofSeconds(30));
        }
    }

    boolean aliasesReady() throws IOException, InterruptedException {
        var response = request("GET", "/_alias/" + names.read() + "," + names.write(), "", REQUEST_TIMEOUT);
        if (!response.successful()) return false;
        final JsonNode indices;
        try {
            indices = mapper.readTree(response.body());
        } catch (IOException invalid) {
            return false;
        }
        if (indices == null || !indices.isObject() || indices.size() != 1) return false;
        var aliases = indices.path(names.index()).path("aliases");
        return aliases.path(names.read()).isObject() && aliases.path(names.write()).path("is_write_index").isBoolean()
                && aliases.path(names.write()).path("is_write_index").booleanValue();
    }

    void finishCandidateImport() throws IOException, InterruptedException {
        var response = request("POST", "/" + names.index() + "/_refresh", "", REQUEST_TIMEOUT);
        if (!response.successful() || mapper.readTree(response.body()).path("_shards").path("failed").asInt(-1) != 0
                || !aliasesReady()) throw new IllegalStateException("Search candidate refresh or alias check failed");
    }

    OpenSearchTransport.Response execute(String method, String path, String json) throws IOException, InterruptedException {
        return request(method, path, json, REQUEST_TIMEOUT);
    }

    @Override
    public void write(String id, long externalVersion, Map<String, Object> document) {
        write(id, externalVersion, document, true);
    }

    void writeSnapshotRow(SearchSnapshotArtifact.Row row) {
        // A version conflict is expected for replay, but not in an isolated, empty candidate.
        write(row.id(), row.externalVersion(), row.document(), false);
    }

    private void write(String id, long externalVersion, Map<String, Object> document, boolean allowStale) {
        String path = "/" + names.write() + "/_doc/" + id + "?require_alias=true&version_type=external&version=" + externalVersion;
        final String json;
        try {
            json = mapper.writeValueAsString(document);
        } catch (IOException ignored) {
            throw new IllegalStateException("Search document serialization failed");
        }
        try {
            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                if (writeOnce(path, json, allowStale)) return;
                if (attempt < MAX_ATTEMPTS) Thread.sleep(250);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Search index write interrupted");
        }
        throw new IllegalStateException("Search index write retries exhausted");
    }

    private boolean writeOnce(String path, String json, boolean allowStale) throws InterruptedException {
        OpenSearchTransport.Response response;
        try {
            response = request("PUT", path, json, REQUEST_TIMEOUT);
        } catch (IOException ignored) {
            return false;
        }
        int status = response.status();
        if (response.successful() || (allowStale && status == 409 && errorType(response.body()).equals("version_conflict_engine_exception"))) {
            return true;
        }
        if (status == 429 || status >= 500) return false;
        throw new IllegalStateException("Search index rejected document (HTTP " + status + ")");
    }

    private OpenSearchTransport.Response request(String method, String path, String json, Duration timeout)
            throws IOException, InterruptedException {
        return transport.execute(method, path, json, timeout);
    }

    private static IndexTransport localTransport(URI endpoint, boolean candidate) {
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2));
        if (candidate) builder.proxy(HttpClient.Builder.NO_PROXY);
        var client = builder.build();
        return (method, path, json, timeout) -> {
            var request = HttpRequest.newBuilder(endpoint.resolve(path))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .method(method, json.isEmpty() ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json))
                    .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return new OpenSearchTransport.Response(response.statusCode(), response.body());
        };
    }

    private String errorType(String body) {
        try {
            var root = mapper.readTree(body);
            return root == null ? "" : root.path("error").path("type").asText("");
        } catch (IOException ignored) {
            return "";
        }
    }

    private record Names(String index, String read, String write) {}

    @FunctionalInterface
    private interface IndexTransport {
        OpenSearchTransport.Response execute(String method, String path, String body, Duration timeout)
                throws IOException, InterruptedException;
    }
}
