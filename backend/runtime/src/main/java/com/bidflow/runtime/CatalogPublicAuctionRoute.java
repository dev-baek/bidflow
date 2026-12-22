package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcPublicAuctionImageReader;
import com.bidflow.application.auction.PublicAuctionProduct;
import com.bidflow.application.auction.SellerProductEdit;
import com.bidflow.application.listing.CutoverProof;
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

final class CatalogPublicAuctionRoute implements AutoCloseable {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private final JdbcPublicAuctionImageReader ownership;
    private final ObjectReader json;
    private final ObjectMapper mapper;
    private CutoverProof localProof;
    private final String root;
    private final HttpClient http;
    private final CatalogRegistrationRoute.Destination aws;

    CatalogPublicAuctionRoute(JdbcPublicAuctionImageReader ownership, ObjectMapper mapper, int port) {
        this(ownership, mapper, localOrigin(port), null, client());
    }

    CatalogPublicAuctionRoute(JdbcPublicAuctionImageReader ownership, ObjectMapper mapper, int port, String secret) {
        this(ownership, mapper, port);
        if (!secret.isBlank()) localProof = new CutoverProof(secret);
    }

    CatalogPublicAuctionRoute(JdbcPublicAuctionImageReader ownership, ObjectMapper mapper, CatalogRegistrationRoute.Destination aws) {
        this(ownership, mapper, aws, client());
    }

    CatalogPublicAuctionRoute(JdbcPublicAuctionImageReader ownership, ObjectMapper mapper, CatalogRegistrationRoute.Destination aws, HttpClient http) {
        this(ownership, mapper, aws.origin(), aws, http);
    }

    private CatalogPublicAuctionRoute(JdbcPublicAuctionImageReader ownership, ObjectMapper mapper, URI origin,
                               CatalogRegistrationRoute.Destination aws, HttpClient http) {
        this.ownership = ownership;
        this.mapper = mapper;
        this.http = http;
        this.aws = aws;
        json = mapper.readerFor(JsonNode.class).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        root = origin + "/internal/v1/auctions/";
    }

    private static URI localOrigin(int port) {
        if (port < 1 || port > 65_535) throw new IllegalArgumentException("Invalid local Catalog port");
        return URI.create("http://127.0.0.1:" + port);
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().connectTimeout(TIMEOUT)
                .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    boolean serves(UUID auctionId) { return ownership.isPublicCatalogAuction(auctionId); }

    @Override public void close() { http.shutdownNow(); }

    Optional<List<UUID>> list(UUID auctionId) {
        return get(auctionId, "/images", "imageIds").map(CatalogPublicAuctionRoute::imageIds);
    }

    Optional<URI> read(UUID auctionId, UUID imageId) {
        return get(auctionId, "/images/" + imageId, "signedUrl").map(this::signedUrl);
    }

    Optional<URI> thumbnail(UUID auctionId) {
        return get(auctionId, "/images/thumbnail", "signedUrl").map(this::signedUrl);
    }

    Optional<PublicAuctionProduct> product(UUID auctionId) {
        return get(auctionId, "/product", "product").map(node -> {
            if (!node.isObject() || node.size() != 3) throw new Unavailable();
            String category = text(node.path("categoryId"), 64);
            String condition = text(node.path("conditionGrade"), 16);
            String description = text(node.path("description"), 5000);
            return new PublicAuctionProduct(category, condition, description);
        });
    }

    private static String text(JsonNode node, int limit) {
        if (!node.isTextual() || node.textValue().isBlank() || node.textValue().codePointCount(0, node.textValue().length()) > limit) throw new Unavailable();
        return node.textValue();
    }

    void stage(UUID auction, String seller, UUID previous, UUID revision, SellerProductEdit edit) {
        post(auction, "/product-revisions", new Stage(seller, previous, revision, edit));
    }

    void copy(UUID auction, String seller, UUID revision, UUID image, UUID upload) {
        post(auction, "/image-copies", new Copy(seller, revision, image, upload, null));
    }

    void copyLegacy(UUID auction, String seller, String source, UUID upload) {
        post(auction, "/image-copies", new Copy(seller, null, null, upload, source));
    }

    private void post(UUID auction, String suffix, Object data) {
        Duration timeout = Duration.ofSeconds(15);
        try {
            var builder = HttpRequest.newBuilder(URI.create(root + auction + suffix)).timeout(timeout)
                    .header("Content-Type", "application/json");
            CutoverProof proof = aws == null ? localProof : aws.registrationProof();
            if (proof != null) builder.header(CutoverProof.HEADER, proof.outbound());
            var request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(data))).build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status == 400 || status == 404) throw new IllegalArgumentException("Catalog rejected product change");
            if (status != 204) throw new Unavailable();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new Unavailable();
        } catch (IOException failure) {
            throw new Unavailable();
        }
    }

    private record Stage(String seller, UUID previous, UUID revision, SellerProductEdit edit) {}
    private record Copy(String seller, UUID revision, UUID imageId, UUID uploadId, String legacySource) {}

    private Optional<JsonNode> get(UUID auctionId, String suffix, String field) {
        UUID revision = ownership.catalogRevision(auctionId);
        String query = revision == null ? "" : "?revision=" + revision;
        var request = HttpRequest.newBuilder(URI.create(root + auctionId + suffix + query))
                .timeout(TIMEOUT).header("Accept", "application/json").GET();
        if (aws != null) request.header(CutoverProof.HEADER, aws.registrationProof().outbound());
        var pending = http.sendAsync(request.build(), info -> info.statusCode() == 200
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

    private URI signedUrl(JsonNode node) {
        if (!node.isTextual()) throw new Unavailable();
        try {
            URI url = URI.create(node.textValue());
            if (aws != null) {
                if (!aws.allowsAwsImageUrl(url) || !url.getPath().matches(
                        "/products/[A-Za-z0-9][A-Za-z0-9._@-]{0,127}/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                    throw new Unavailable();
                }
                return url;
            }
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
