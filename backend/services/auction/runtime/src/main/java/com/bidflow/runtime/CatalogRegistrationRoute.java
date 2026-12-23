package com.bidflow.runtime;

import com.bidflow.application.listing.CatalogWithdrawalContract;
import com.bidflow.application.listing.CutoverProof;
import com.bidflow.application.storage.ProductImagePolicy;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@RestController
@Profile({CatalogRegistrationRoute.LOCAL_CUTOVER_PROFILE, "catalog-aws", "catalog-aws-events"})
class CatalogRegistrationRoute implements HandlerInterceptor, WebMvcConfigurer, AutoCloseable {
    static final String LOCAL_CUTOVER_PROFILE = "local & catalog-creation & catalog-cutover & !verification & !msk";
    private static final String UPLOAD = "/api/v1/uploads/presign";
    private static final String LISTINGS = "/api/v1/listings";
    private static final String RECEIPT = "/api/v1/me/listing-registration";
    private static final String KEY = "Idempotency-Key";
    private static final String UNAVAILABLE = "LISTING_REGISTRATION_UNAVAILABLE";
    private static final Pattern ACTOR = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._@-]{0,127}");
    private static final int REQUEST_LIMIT = 65_536;
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private final JdbcTemplate database;
    private final ObjectReader json;
    private final Destination destination;
    private final HttpClient client;
    private MemberAccounts members;

    @Autowired(required = false)
    void setMemberAccounts(MemberAccounts members) { this.members = members; }

    @Autowired
    CatalogRegistrationRoute(JdbcTemplate database, ObjectMapper mapper, Environment env, ObjectProvider<JwtDecoder> decoders) {
        this(database, mapper, env.matchesProfiles("catalog-aws", "catalog-aws-events") ? awsDestination(env, decoders.getIfAvailable() != null)
                : localDestination(env.getProperty("bidflow.catalog.registration-port", Integer.class, 8082),
                        env.getProperty("server.address", ""), env.getProperty("bidflow.catalog.cutover-secret", "")), httpClient());
    }

    CatalogRegistrationRoute(JdbcTemplate database, ObjectMapper mapper, int port, String bindAddress, String secret) {
        this(database, mapper, localDestination(port, bindAddress, secret), httpClient());
    }

    CatalogRegistrationRoute(JdbcTemplate database, ObjectMapper mapper, Destination destination, HttpClient client) {
        this.database = database;
        this.destination = destination;
        this.client = client;
        json = mapper.readerFor(JsonNode.class).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    private static Destination localDestination(int port, String bindAddress, String secret) {
        if (!"127.0.0.1".equals(bindAddress) || port < 1 || port > 65_535) {
            throw new IllegalArgumentException("Catalog registration route requires explicit loopback binding and a valid port");
        }
        var proof = new CutoverProof(secret);
        return new Destination(URI.create("http://127.0.0.1:" + port), proof, proof, null, true);
    }

    static Destination awsDestination(Environment env, boolean cognito) {
        boolean awsEvents = env.matchesProfiles("catalog-aws-events");
        if (!env.matchesProfiles("verification & catalog-aws") || env.matchesProfiles("local", "local-catalog", "e2e", "catalog-cutover")
                || (awsEvents && !env.matchesProfiles("msk")) || !cognito) {
            throw new IllegalArgumentException("AWS Catalog registration requires verification and Cognito without local profiles");
        }
        URI origin = CutoverProof.httpsOrigin(env.getProperty("bidflow.catalog.aws-origin", ""));
        var forward = new CutoverProof(env.getProperty("bidflow.catalog.aws-registration-proof", ""));
        var reverse = new CutoverProof(env.getProperty("bidflow.catalog.aws-retirement-proof", ""));
        if (forward.outbound().equals(reverse.outbound())) throw new IllegalArgumentException("AWS Catalog proofs must differ");
        String bucket = env.getProperty("bidflow.catalog.aws-images-bucket", "");
        if (!bucket.matches("bidflow-verification-[0-9]{12}-images")) {
            throw new IllegalArgumentException("AWS Catalog requires a dedicated verification image bucket");
        }
        return new Destination(origin, forward, reverse, bucket + ".s3.ap-northeast-1.amazonaws.com", awsEvents);
    }

    record Destination(URI origin, CutoverProof registrationProof, CutoverProof retirementProof, String imageHost, boolean writesEnabled) {
        boolean aws() { return imageHost != null; }
        boolean allowsAwsImageUrl(URI url) {
            return "https".equals(url.getScheme()) && imageHost.equals(url.getHost()) && standardHttpsPort(url)
                    && url.getRawUserInfo() == null && url.getRawFragment() == null
                    && url.getRawQuery() != null && !url.getRawQuery().isBlank();
        }
    }

    Destination destination() { return destination; }

    boolean freezeMember(String subject, long version) {
        int status = memberGateRequest(CatalogWithdrawalContract.FREEZE, subject, version);
        if (status == 204) return true;
        if (status == 409) return false;
        throw new IllegalStateException("Catalog did not confirm the member gate");
    }

    void thawMember(String subject, long version) {
        if (memberGateRequest(CatalogWithdrawalContract.THAW, subject, version) != 204) {
            throw new IllegalStateException("Catalog did not confirm release of the member gate");
        }
    }

    private int memberGateRequest(String path, String subject, long version) {
        if (!ACTOR.matcher(subject).matches() || version < 1) throw new IllegalArgumentException("Invalid member gate request");
        var request = HttpRequest.newBuilder(destination.origin().resolve(path)).timeout(TIMEOUT)
                .header("X-Actor-Id", subject).header(CatalogWithdrawalContract.VERSION, Long.toString(version))
                .header(CutoverProof.HEADER, destination.registrationProof().outbound())
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        var pending = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        try {
            return pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).statusCode();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Catalog member gate interrupted", failure);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IllegalStateException("Catalog member gate unavailable", failure);
        } finally {
            pending.cancel(true);
        }
    }

    private static HttpClient httpClient() {
        return HttpClient.newBuilder().connectTimeout(TIMEOUT).proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns(UPLOAD, LISTINGS, RECEIPT);
    }

    // Register a handler so status does not depend on a static-resource mapping.
    @GetMapping(RECEIPT)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    void statusWithoutRoute() { }

    @GetMapping(CutoverProof.RETIREMENT_PATH)
    ResponseEntity<Void> retirement(HttpServletRequest request) {
        HttpStatus status = !destination.retirementProof().matches(request.getHeaders(CutoverProof.HEADER)) ? HttpStatus.UNAUTHORIZED
                : registrationWritesOpen() ? HttpStatus.NO_CONTENT : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status).header("Cache-Control", "no-store").build();
    }

    @Override public void close() { client.shutdownNow(); }

    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (destination.aws() && ("GET".equals(request.getMethod()) || "POST".equals(request.getMethod()))
                && !Set.of(UPLOAD, LISTINGS, RECEIPT).contains(path)) return error(response, 400, "INVALID_CATALOG_REQUEST");
        boolean post = "POST".equals(request.getMethod()) && (path.equals(UPLOAD) || path.equals(LISTINGS));
        if (!post && !("GET".equals(request.getMethod()) && path.equals(RECEIPT))) return true;
        var principal = request.getUserPrincipal();
        String actor = destination.aws()
                ? principal instanceof JwtAuthenticationToken jwt && jwt.isAuthenticated() ? jwt.getToken().getSubject() : null
                : principal == null ? null : principal.getName();
        if (actor == null || !ACTOR.matcher(actor).matches()) return error(response, 401, "UNAUTHORIZED");
        if (post && members != null) members.checkTrade(actor);
        if (request.getQueryString() != null) return error(response, 400, "INVALID_CATALOG_REQUEST");
        var outgoing = HttpRequest.newBuilder(destination.origin().resolve(path)).timeout(TIMEOUT)
                .header("Accept", "application/json").header("X-Actor-Id", actor)
                .header(CutoverProof.HEADER, destination.registrationProof().outbound());
        if (!path.equals(UPLOAD)) {
            var keys = Collections.list(request.getHeaders(KEY));
            if (keys.size() != 1 || keys.getFirst().isBlank() || keys.getFirst().length() > 128) {
                return error(response, 400, "INVALID_CATALOG_REQUEST");
            }
            try { outgoing.header(KEY, keys.getFirst()); }
            catch (IllegalArgumentException invalid) { return error(response, 400, "INVALID_CATALOG_REQUEST"); }
        }
        if (!(post ? registrationWritesOpen() : retired())) return error(response, 503, UNAVAILABLE);
        if (post) {
            if (!isJson(request.getContentType())) return error(response, 415, "INVALID_CATALOG_REQUEST");
            if (request.getContentLengthLong() > REQUEST_LIMIT) return error(response, 413, "INVALID_CATALOG_REQUEST");
            byte[] body = request.getInputStream().readNBytes(REQUEST_LIMIT + 1);
            if (body.length > REQUEST_LIMIT) return error(response, 413, "INVALID_CATALOG_REQUEST");
            outgoing.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        } else outgoing.GET();

        var upstream = client.sendAsync(outgoing.build(), ignored -> new BoundedHttpBody());
        try {
            var result = upstream.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            int status = result.statusCode();
            if (status == 404 && path.equals(RECEIPT)) return send(response, 404, null);
            if (status == 400) return error(response, 400, knownCode(result.body(), 400));
            if (status == 403 && path.equals(LISTINGS) && "ACCOUNT_INACTIVE".equals(knownCode(result.body(), 403))) {
                return error(response, 403, "ACCOUNT_INACTIVE");
            }
            if (status == 409 && path.equals(LISTINGS)) {
                String code = knownCode(result.body(), 409);
                return code == null ? error(response, 503, UNAVAILABLE) : error(response, 409, code);
            }
            if (validReply(path, status, json.readValue(result.body()), actor)) {
                return send(response, status, result.body());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | IOException invalidOrUnavailable) {
            return error(response, 503, UNAVAILABLE);
        } finally {
            upstream.cancel(true);
        }
        return error(response, 503, UNAVAILABLE);
    }

    private boolean registrationWritesOpen() {
        if (!destination.writesEnabled()) return false;
        if (!destination.aws()) return retired();
        try {
            return Boolean.TRUE.equals(database.queryForObject("""
                    select phase = 'RETIRED' and catalog_writes_enabled
                    from public.legacy_listing_write_gate where singleton
                    """, Boolean.class));
        } catch (DataAccessException unavailable) {
            return false;
        }
    }

    private boolean retired() {
        try {
            return "RETIRED".equals(database.queryForObject(
                    "select phase from legacy_listing_write_gate where singleton", String.class));
        } catch (DataAccessException unavailable) {
            return false;
        }
    }

    private String knownCode(byte[] body, int status) throws IOException {
        JsonNode node = json.readValue(body);
        String code = node == null ? "" : node.path("code").asText();
        if (status == 400) return code.equals("INVALID_WON_AMOUNT") ? code : "INVALID_CATALOG_REQUEST";
        if (status == 403) return code.equals("ACCOUNT_INACTIVE") ? code : null;
        return Set.of("UPLOAD_NOT_READY", "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH").contains(code) ? code : null;
    }

    private boolean validReply(String path, int status, JsonNode node, String actor) {
        if (node == null || !node.isObject()) return false;
        if (path.equals(UPLOAD)) return status == 201 && uploadReply(node, actor);
        if (path.equals(LISTINGS) && status == 201) {
            return node.size() == 3 && uuid(node, "productId") && uuid(node, "auctionId")
                    && "SCHEDULED".equals(node.path("status").asText());
        }
        if ((path.equals(LISTINGS) ? status != 202 : status != 200)
                || !uuid(node, "registrationId") || !uuid(node, "productId")) return false;
        return switch (node.path("state").asText()) {
            case "PENDING" -> node.size() == 3;
            case "CREATED" -> node.size() == 4 && uuid(node, "auctionId");
            case "REJECTED" -> node.size() == 4
                    && Set.of("START_TIME_PASSED", "INVALID_SCHEDULE").contains(node.path("reasonCode").asText());
            default -> false;
        };
    }

    private boolean uploadReply(JsonNode node, String actor) {
        var headers = node.path("requiredHeaders");
        if (node.size() != 5 || !uuid(node, "uploadId")
                || !("products/" + actor + "/" + node.get("uploadId").asText()).equals(node.path("objectKey").asText())
                || !headers.isObject() || headers.size() != (destination.aws() ? 2 : 1)
                || !ProductImagePolicy.allowsContentType(headers.path("Content-Type").asText())) return false;
        try {
            Instant.parse(node.path("expiresAt").asText());
            URI url = URI.create(node.path("uploadUrl").asText());
            if (url.getRawUserInfo() != null || url.getRawFragment() != null) return false;
            if (destination.aws()) {
                return "*".equals(headers.path("If-None-Match").asText()) && destination.allowsAwsImageUrl(url)
                        && ("/" + node.get("objectKey").asText()).equals(url.getPath());
            }
            return "http".equals(url.getScheme()) && "127.0.0.1".equals(url.getHost())
                    && url.getPort() > 0 && url.getPort() <= 65_535;
        } catch (DateTimeParseException | IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean standardHttpsPort(URI uri) { return uri.getPort() == -1 || uri.getPort() == 443; }

    private static boolean uuid(JsonNode node, String field) {
        String value = node.path(field).asText();
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private static boolean isJson(String value) {
        try { return value != null && MediaType.APPLICATION_JSON.includes(MediaType.parseMediaType(value)); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private static boolean error(HttpServletResponse response, int status, String code) throws IOException {
        return send(response, status, ("{\"code\":\"" + code + "\"}").getBytes(StandardCharsets.UTF_8));
    }

    private static boolean send(HttpServletResponse response, int status, byte[] body) throws IOException {
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        if (body != null) {
            response.setContentType("application/json");
            response.getOutputStream().write(body);
        }
        return false;
    }
}
