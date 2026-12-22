package com.bidflow.searchquery.opensearch;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.regex.Pattern;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.InstanceProfileCredentialsProvider;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;

public final class AwsOpenSearchTransport implements OpenSearchTransport, AutoCloseable {
    private static final int MAX_PROJECTION_RESPONSE = 1_048_576;
    private final URI endpoint;
    private final String region;
    private final AwsCredentialsProvider credentials;
    private final SdkHttpClient client;
    private final Clock clock;
    private final ProjectionPaths projection;
    private final AwsV4HttpSigner signer = AwsV4HttpSigner.create();

    public static OpenSearchTransport create(String endpoint, String region) {
        return create(endpoint, region, null);
    }

    public static AwsOpenSearchTransport forProjection(String endpoint, String region, String readAlias, String writeAlias) {
        return create(endpoint, region, new ProjectionPaths(readAlias, writeAlias));
    }

    private static AwsOpenSearchTransport create(String endpoint, String region, ProjectionPaths projection) {
        var uri = managedEndpoint(endpoint, region);
        var client = UrlConnectionHttpClient.builder()
                .connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(5)).build();
        return new AwsOpenSearchTransport(uri, region, InstanceProfileCredentialsProvider.create(), client, Clock.systemUTC(), projection);
    }

    AwsOpenSearchTransport(URI endpoint, String region, AwsCredentialsProvider credentials, SdkHttpClient client, Clock clock,
                           ProjectionPaths projection) {
        this.endpoint = endpoint;
        this.region = region;
        this.credentials = credentials;
        this.client = client;
        this.clock = clock;
        this.projection = projection;
    }

    private static URI managedEndpoint(String value, String region) {
        URI uri;
        try { uri = value == null ? null : URI.create(value); }
        catch (IllegalArgumentException exception) { uri = null; }
        if (uri == null || !"ap-northeast-1".equals(region) || !"https".equals(uri.getScheme())
                || uri.getHost() == null || !uri.getHost().matches("vpc-bidflow-verification-search-[a-z0-9-]+\\.ap-northeast-1\\.es\\.amazonaws\\.com")
                || uri.getPort() != -1 || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
            throw new IllegalArgumentException("Managed OpenSearch requires a private Tokyo HTTPS endpoint and Region.");
        }
        return uri;
    }

    @Override public Response execute(String method, String path, String json) throws IOException {
        if (!path.startsWith("/") || path.startsWith("//") || (projection != null && !projection.allows(method, path))) {
            throw new IOException("Invalid OpenSearch request path.");
        }
        try {
            var request = SdkHttpRequest.builder().uri(endpoint.resolve(path)).method(SdkHttpMethod.fromValue(method))
                    .putHeader("Content-Type", "application/json");
            if (projection == null && "PUT".equals(method)) request.putRawQueryParameter("require_alias", "true");
            boolean hasBody = !"GET".equals(method);
            var signed = signer.sign(input -> {
                input.identity(credentials.resolveCredentials()).request(request.build())
                        .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, "es")
                        .putProperty(AwsV4HttpSigner.REGION_NAME, region)
                        .putProperty(AwsV4HttpSigner.SIGNING_CLOCK, clock);
                if (hasBody) input.payload(ContentStreamProvider.fromUtf8String(json));
            });
            var outgoing = HttpExecuteRequest.builder().request(signed.request());
            // A payload stream makes HttpURLConnection switch a GET to POST, even if the stream is empty.
            if (hasBody) outgoing.contentStreamProvider(signed.payload().orElseThrow());
            var response = client.prepareRequest(outgoing.build()).call();
            try (var body = response.responseBody().orElse(null)) {
                int status = response.httpResponse().statusCode();
                boolean success = response.httpResponse().isSuccessful();
                boolean read = (success && ("POST".equals(method) || (projection != null && "GET".equals(method))))
                        || (projection != null && status == 409 && "PUT".equals(method));
                if (!read || body == null) return new Response(status, "");
                byte[] bytes = projection == null ? body.readAllBytes() : body.readNBytes(MAX_PROJECTION_RESPONSE + 1);
                if (projection != null && bytes.length > MAX_PROJECTION_RESPONSE) throw new IOException();
                return new Response(status, new String(bytes, StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException exception) {
            // SDK errors can contain request or credential details; only surface a fixed failure.
            throw new IOException("Managed OpenSearch request failed.");
        }
    }

    static final class ProjectionPaths {
        private final String aliases;
        private final String search;
        private final Pattern write;

        ProjectionPaths(String readAlias, String writeAlias) {
            if (!readAlias.matches("[a-z0-9-]+") || !writeAlias.matches("[a-z0-9-]+") || readAlias.equals(writeAlias)) {
                throw new IllegalArgumentException("Invalid OpenSearch projection aliases.");
            }
            aliases = "/_alias/" + readAlias + "," + writeAlias;
            search = "/" + readAlias + "/_search";
            write = Pattern.compile(Pattern.quote("/" + writeAlias + "/_doc/")
                    + "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"
                    + Pattern.quote("?require_alias=true&version_type=external&version=") + "[1-9][0-9]{0,18}");
        }

        boolean allows(String method, String path) {
            return switch (method) {
                case "GET" -> aliases.equals(path);
                case "POST" -> search.equals(path);
                case "PUT" -> write.matcher(path).matches();
                default -> false;
            };
        }
    }

    @Override public void close() {
        try (client) {
            if (credentials instanceof InstanceProfileCredentialsProvider provider) provider.close();
        }
    }
}
