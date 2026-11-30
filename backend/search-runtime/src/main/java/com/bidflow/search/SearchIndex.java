package com.bidflow.search;

import com.bidflow.searchquery.opensearch.OpenSearchTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

class SearchIndex implements SearchStateConsumer.IndexWriter {
    static final String INDEX = "bidflow-search-v1";
    static final String READ = "bidflow-search-read";
    static final String WRITE = "bidflow-search-write";
    private static final int MAX_ATTEMPTS = 3;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(3);
    private final ObjectMapper mapper;
    private final URI endpoint;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    SearchIndex(ObjectMapper mapper, URI endpoint) {
        this.mapper = mapper;
        this.endpoint = endpoint;
    }

    @PostConstruct
    void provision() throws IOException, InterruptedException {
        String definition;
        try (var resource = SearchIndex.class.getResourceAsStream("/search-index.json")) {
            definition = new String(resource.readAllBytes(), StandardCharsets.UTF_8);
        }
        var response = request("PUT", "/" + INDEX, definition, Duration.ofSeconds(30));
        if (!(success(response.statusCode()) || (response.statusCode() == 400
                && errorType(response.body()).equals("resource_already_exists_exception"))) || !aliasesReady()) {
            throw new IllegalStateException("Search index or aliases could not be initialized");
        }
    }

    boolean aliasesReady() throws IOException, InterruptedException {
        var response = request("GET", "/_alias/" + READ + "," + WRITE, "", REQUEST_TIMEOUT);
        if (!success(response.statusCode())) return false;
        var indices = mapper.readTree(response.body());
        var aliases = indices.path(INDEX).path("aliases");
        return indices.size() == 1 && aliases.has(READ) && aliases.path(WRITE).path("is_write_index").asBoolean(false);
    }

    OpenSearchTransport.Response execute(String method, String path, String json) throws IOException, InterruptedException {
        var response = request(method, path, json, REQUEST_TIMEOUT);
        return new OpenSearchTransport.Response(response.statusCode(), response.body());
    }

    @Override
    public void write(String id, long externalVersion, Map<String, Object> document) {
        String path = "/" + WRITE + "/_doc/" + id + "?require_alias=true&version_type=external&version=" + externalVersion;
        final String json;
        try {
            json = mapper.writeValueAsString(document);
        } catch (IOException ignored) {
            throw new IllegalStateException("Search document serialization failed");
        }
        try {
            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                if (writeOnce(path, json)) return;
                if (attempt < MAX_ATTEMPTS) Thread.sleep(250);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Search index write interrupted");
        }
        throw new IllegalStateException("Search index write retries exhausted");
    }

    private boolean writeOnce(String path, String json) throws InterruptedException {
        HttpResponse<String> response;
        try {
            response = request("PUT", path, json, REQUEST_TIMEOUT);
        } catch (IOException ignored) {
            return false;
        }
        int status = response.statusCode();
        if (success(status) || (status == 409 && errorType(response.body()).equals("version_conflict_engine_exception"))) {
            return true;
        }
        if (status == 429 || status >= 500) return false;
        throw new IllegalStateException("Search index rejected document (HTTP " + status + ")");
    }

    private HttpResponse<String> request(String method, String path, String json, Duration timeout)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(endpoint.resolve(path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .method(method, json.isEmpty() ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String errorType(String body) {
        try {
            var root = mapper.readTree(body);
            return root == null ? "" : root.path("error").path("type").asText("");
        } catch (IOException ignored) {
            return "";
        }
    }

    private static boolean success(int status) {
        return status >= 200 && status < 300;
    }
}
