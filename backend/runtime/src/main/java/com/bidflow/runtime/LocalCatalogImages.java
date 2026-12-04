package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcPublicAuctionImageReader;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class LocalCatalogImages implements AutoCloseable {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private final JdbcPublicAuctionImageReader ownership;
    private final ObjectReader json;
    private final String root;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT)
            .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).build();

    LocalCatalogImages(JdbcPublicAuctionImageReader ownership, ObjectMapper mapper, int port) {
        if (port < 1 || port > 65_535) throw new IllegalArgumentException("Invalid local Catalog port");
        this.ownership = ownership;
        json = mapper.readerFor(JsonNode.class).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        root = "http://127.0.0.1:" + port + "/internal/v1/auctions/";
    }

    boolean serves(UUID auctionId) { return ownership.isPublicCatalogAuction(auctionId); }

    @Override public void close() { http.shutdownNow(); }

    Optional<List<UUID>> list(UUID auctionId) {
        return get(auctionId, "", "imageIds").map(LocalCatalogImages::imageIds);
    }

    Optional<URI> read(UUID auctionId, UUID imageId) {
        return get(auctionId, "/" + imageId, "signedUrl").map(LocalCatalogImages::signedUrl);
    }

    Optional<URI> thumbnail(UUID auctionId) {
        return get(auctionId, "/thumbnail", "signedUrl").map(LocalCatalogImages::signedUrl);
    }

    private Optional<JsonNode> get(UUID auctionId, String suffix, String field) {
        var request = HttpRequest.newBuilder(URI.create(root + auctionId + "/images" + suffix))
                .timeout(TIMEOUT).header("Accept", "application/json").GET().build();
        var pending = http.sendAsync(request, info -> info.statusCode() == 200
                ? new BoundedHttpBody() : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            var result = pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (result.statusCode() == 404) return Optional.empty();
            if (result.statusCode() != 200) throw new Unavailable();
            JsonNode body = json.readValue(result.body());
            if (body == null || !body.isObject() || body.size() != 1 || !body.hasNonNull(field)) throw new Unavailable();
            return Optional.of(body.get(field));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Unavailable();
        } catch (IOException | ExecutionException | TimeoutException failure) {
            throw new Unavailable();
        } finally {
            pending.cancel(true);
        }
    }

    private static List<UUID> imageIds(JsonNode node) {
        if (!node.isArray() || node.size() > 10) throw new Unavailable();
        var result = new ArrayList<UUID>();
        for (JsonNode item : node) {
            try {
                if (!item.isTextual()) throw new Unavailable();
                UUID id = UUID.fromString(item.textValue());
                if (!id.toString().equals(item.textValue()) || result.contains(id)) throw new Unavailable();
                result.add(id);
            } catch (IllegalArgumentException invalid) {
                throw new Unavailable();
            }
        }
        return List.copyOf(result);
    }

    private static URI signedUrl(JsonNode node) {
        if (!node.isTextual()) throw new Unavailable();
        try {
            URI url = URI.create(node.textValue());
            if (!"http".equals(url.getScheme()) || !"127.0.0.1".equals(url.getHost())
                    || url.getPort() < 1 || url.getPort() > 65_535 || url.getRawUserInfo() != null
                    || url.getRawFragment() != null) throw new Unavailable();
            return url;
        } catch (IllegalArgumentException invalid) {
            throw new Unavailable();
        }
    }

    static final class Unavailable extends RuntimeException { }
}
