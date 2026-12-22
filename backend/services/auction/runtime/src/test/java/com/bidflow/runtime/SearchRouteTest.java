package com.bidflow.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.application.auction.AuctionDetailSnapshot;
import com.bidflow.application.auction.AuctionDetailSnapshotReader;
import com.bidflow.application.bid.BidRequestIdempotencyService;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

class SearchRouteTest {
    private static final String PATH = "/api/v1/listings/search";
    private HttpServer server;
    private final AtomicInteger visits = new AtomicInteger();
    private final AtomicInteger redirects = new AtomicInteger();
    private final AtomicInteger upstreamStatus = new AtomicInteger(200);
    private final AtomicReference<String> rawQuery = new AtomicReference<>();
    private final AtomicReference<Map<String, List<String>>> sent = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>("{\"items\":[],\"nextCursor\":\"from-candidate\"}");
    private final MockEnvironment environment = new MockEnvironment();

    @BeforeEach void start() throws Exception {
        environment.setActiveProfiles("local");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PATH, exchange -> {
            try (exchange) {
                visits.incrementAndGet();
                rawQuery.set(exchange.getRequestURI().getRawQuery());
                sent.set(new TreeMap<>(exchange.getRequestHeaders()));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Set-Cookie", "upstream=not-relayed");
                if (upstreamStatus.get() == 302) exchange.getResponseHeaders().set("Location", "/redirected");
                byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(upstreamStatus.get(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.createContext("/redirected", exchange -> {
            try (exchange) {
                redirects.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
    }

    @AfterEach void stop() { if (server != null) server.stop(0); }

    @Test void relaysOnlyGetWithOriginalQueryAndNoCallerIdentity() throws Exception {
        var mvc = routes("candidate");
        String query = "q=a%2Bb%20c&status=ACTIVE&size=10";
        mvc.perform(get(URI.create(PATH + "?" + query)).header("Authorization", "Bearer test")
                        .header("X-Actor-Id", "test").header("X-Search-Target", "https://not-used.example")
                        .cookie(new Cookie("session", "fake")).header("Origin", "http://localhost:5173"))
                .andExpect(status().isOk()).andExpect(content().json(body.get()))
                .andExpect(header().doesNotExist("Set-Cookie"))
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"));
        assertThat(rawQuery.get()).isEqualTo(query);
        assertThat(sent.get().keySet().stream().map(key -> key.toLowerCase(Locale.ROOT)))
                .doesNotContain("authorization", "cookie", "x-actor-id", "x-search-target", "origin");
        mvc.perform(get("/api/v1/auctions/one")).andExpect(content().string("auction"));
        mvc.perform(post(PATH)).andExpect(content().string("unchanged"));
        mvc.perform(head(PATH)).andExpect(status().isOk());
        assertThat(visits).hasValue(1);
    }

    @Test void keepsOnlyExpectedErrorsAndDoesNotRedirectOrFallBack() throws Exception {
        var mvc = routes("candidate");
        upstreamStatus.set(400);
        mvc.perform(get(PATH)).andExpect(status().isBadRequest())
                .andExpect(content().json("{\"code\":\"INVALID_SEARCH_QUERY\"}"));
        upstreamStatus.set(302);
        mvc.perform(get(PATH)).andExpect(status().isServiceUnavailable());
        assertThat(redirects).hasValue(0);
        upstreamStatus.set(503);
        mvc.perform(get(PATH)).andExpect(status().isServiceUnavailable());
        server.stop(0);
        server = null;
        mvc.perform(get(PATH)).andExpect(status().isServiceUnavailable())
                .andExpect(content().json("{\"code\":\"SEARCH_UNAVAILABLE\"}"));
    }

    @Test void defaultAndHoldModesNeverContactTheCandidate() throws Exception {
        routes("legacy").perform(get(PATH)).andExpect(content().string("legacy"));
        routes("unavailable").perform(get(PATH)).andExpect(status().isServiceUnavailable());
        assertThat(visits).hasValue(0);
    }

    @Test void refusesOptInOutsideLocalOrAlongsideVerification() {
        for (String[] profiles : new String[][]{{"verification"}, {"local", "verification"}, {}}) {
            environment.setActiveProfiles(profiles);
            assertThatThrownBy(() -> routes("candidate")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> routes("unavailable")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void onlyAllowsStoppingLegacySearchWhenRequestsAreNotUsingItLocally() {
        environment.setProperty("bidflow.search.legacy-consumer-enabled", "false");
        routes("candidate");
        routes("unavailable");
        assertThatThrownBy(() -> routes("legacy")).isInstanceOf(IllegalArgumentException.class);
        environment.setActiveProfiles();
        assertThatThrownBy(() -> routes("legacy")).isInstanceOf(IllegalArgumentException.class);
        environment.setActiveProfiles("local", "verification");
        assertThatThrownBy(() -> routes("legacy")).isInstanceOf(IllegalArgumentException.class);
        environment.setProperty("bidflow.search.legacy-consumer-enabled", "typo");
        assertThatThrownBy(() -> routes("legacy")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsOversizedOrMalformedSuccessResponses() throws Exception {
        var mvc = routes("candidate");
        body.set(" ".repeat(1_048_577));
        mvc.perform(get(PATH)).andExpect(status().isServiceUnavailable());
        body.set("{\"unexpected\":\"value\"}");
        mvc.perform(get(PATH)).andExpect(status().isServiceUnavailable());
    }

    @Test void managedRouteRequiresVerificationAndAnExplicitHttpsOrigin() {
        String origin = "https://search.internal.example";
        var env = managed(origin);
        for (String invalid : List.of("", "http://search.internal.example", "https://127.0.0.1",
                "https://[::1]", origin + "/path", origin + "?query", origin + "#fragment",
                origin + ":8081", "https://user@search.internal.example")) {
            assertThatThrownBy(() -> new SearchRoute("legacy", 8081, managed(invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new SearchRoute("candidate", 8081, env)).isInstanceOf(IllegalArgumentException.class);
        env.addActiveProfile("local");
        assertThatThrownBy(() -> new SearchRoute("legacy", 8081, env)).isInstanceOf(IllegalArgumentException.class);
        env.setActiveProfiles("search-aws");
        assertThatThrownBy(() -> new SearchRoute("legacy", 8081, env)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test @SuppressWarnings("unchecked")
    void managedProxySendsOnlyTheQueryAndAnOutageDoesNotInterceptAuctionRoutes() throws Exception {
        var client = mock(HttpClient.class);
        var response = (HttpResponse<byte[]>) mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(body.get().getBytes(StandardCharsets.UTF_8));
        when(client.sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenReturn(CompletableFuture.completedFuture(response))
                .thenReturn(CompletableFuture.failedFuture(new java.io.IOException("internal-only detail")));
        var auctionId = UUID.randomUUID();
        var bidId = UUID.randomUUID();
        var snapshots = mock(AuctionDetailSnapshotReader.class);
        var bids = mock(BidRequestIdempotencyService.class);
        when(snapshots.findByAuctionId(auctionId)).thenReturn(Optional.of(new AuctionDetailSnapshot(auctionId,
                "Camera", false, 100, Instant.parse("2029-12-31T23:30:00Z"), Instant.parse("2030-01-01T00:00:00Z"), "ACTIVE", 1, null, null, 100, 0, null, false)));
        when(bids.receive(eq("bidder"), eq("bid-1"), anyString(), any())).thenReturn(bidId);
        var route = new SearchRoute("legacy", 8081, managed("https://search.internal.example"), client);
        var mvc = MockMvcBuilders.standaloneSetup(new SearchRoute.ManagedSearchEndpoint(),
                        new AuctionDetailController(snapshots, Clock.systemUTC(), Optional.empty()), new BidRequestController(bids))
                .addInterceptors(route).build();
        mvc.perform(get(URI.create(PATH + "?q=camera%2Blens")).header("Authorization", "Bearer test")
                        .header("X-Search-Target", "https://not-used.example").cookie(new Cookie("session", "fake")))
                .andExpect(status().isOk()).andExpect(content().json(body.get()));
        mvc.perform(get(PATH)).andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("{\"code\":\"SEARCH_UNAVAILABLE\"}"));
        String detail = "/api/v1/auctions/" + auctionId;
        mvc.perform(get(detail)).andExpect(status().isOk())
                .andExpect(content().json("{\"title\":\"Camera\"}"));
        mvc.perform(post(detail + "/bid-requests").principal(() -> "bidder").header("Idempotency-Key", "bid-1")
                        .contentType("application/json").content("{\"bidKind\":\"DIRECT\",\"amount\":12000}"))
                .andExpect(status().isAccepted()).andExpect(content().json("{\"bidRequestId\":\"" + bidId + "\"}"));

        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(client, times(2)).sendAsync(requests.capture(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any());
        var query = requests.getAllValues().getFirst();
        assertThat(query.uri().toString()).isEqualTo("https://search.internal.example" + PATH + "?q=camera%2Blens");
        assertThat(query.headers().map()).containsOnlyKeys("Accept");
    }

    private static MockEnvironment managed(String origin) {
        var env = new MockEnvironment().withProperty("bidflow.search.aws-origin", origin);
        env.setActiveProfiles("verification", "search-aws");
        return env;
    }

    @Test void mvcCorsPreflightDoesNotCallTheCandidate() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.getEnvironment().setActiveProfiles("local");
            TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context, "bidflow.search.route=candidate",
                    "bidflow.search.candidate-port=" + server.getAddress().getPort());
            context.register(Mvc.class, Probe.class, LocalCorsConfiguration.class, SearchRoute.class);
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            mvc.perform(options(PATH).header("Origin", "http://localhost:5173").header("Access-Control-Request-Method", "GET"))
                    .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"));
            mvc.perform(get(PATH)).andExpect(content().json(body.get()));
            assertThat(visits).hasValue(1);
        }
    }

    private MockMvc routes(String mode) {
        var route = new SearchRoute(mode, server.getAddress().getPort(), environment);
        return MockMvcBuilders.standaloneSetup(new Probe()).addInterceptors(route).build();
    }

    @EnableWebMvc
    static class Mvc {}

    @RestController
    @CrossOrigin(origins = "http://localhost:5173")
    static class Probe {
        @GetMapping(PATH) String search() { return "legacy"; }
        @GetMapping("/api/v1/auctions/{id}") String auction() { return "auction"; }
        @PostMapping(PATH) String unchanged() { return "unchanged"; }
    }
}
