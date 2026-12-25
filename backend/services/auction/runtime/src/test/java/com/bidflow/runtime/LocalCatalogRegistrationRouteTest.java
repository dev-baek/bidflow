package com.bidflow.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.bidflow.application.listing.CutoverProof;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

class LocalCatalogRegistrationRouteTest {
    private static final String LISTINGS = "/api/v1/listings";
    private static final String RECEIPT = "/api/v1/me/listing-registration";
    private static final String UPLOAD = "/api/v1/uploads/presign";
    private static final String ID = "af393ec5-c813-4144-bc8e-506b2cee2b71";
    private static final String PROOF = "ab".repeat(32);

    @Test void cutoverRequiresRetirementAndNeverFallsBackWhenCatalogFails() throws Exception {
        var database = mock(JdbcTemplate.class);
        var calls = new AtomicInteger();
        var code = new AtomicInteger(202);
        var receiptCode = new AtomicInteger(200);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                if (!"alice".equals(headers.getFirst("X-Actor-Id"))
                        || !PROOF.equals(headers.getFirst(CutoverProof.HEADER))
                        || headers.containsKey("Cookie") || headers.containsKey("Authorization")) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                if (!path.equals(UPLOAD) && !"same-key".equals(headers.getFirst("Idempotency-Key"))) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                if ("POST".equals(exchange.getRequestMethod())
                        && !new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).equals("{}")) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                int result = path.equals(RECEIPT) ? receiptCode.get() : path.equals(UPLOAD) ? 201 : code.get();
                String json = switch (result) {
                    case 201 -> path.equals(UPLOAD)
                            ? """
                              {"uploadId":"%s","objectKey":"products/alice/%s","uploadUrl":"http://127.0.0.1:8333/signed",
                               "requiredHeaders":{"Content-Type":"image/jpeg"},"expiresAt":"2030-01-01T00:00:00Z"}
                              """.formatted(ID, ID)
                            : "{\"productId\":\"" + ID + "\",\"auctionId\":\"" + ID + "\",\"status\":\"SCHEDULED\"}";
                    case 200, 202 -> "{\"registrationId\":\"" + ID + "\",\"productId\":\"" + ID + "\",\"state\":\"PENDING\"}";
                    case 409 -> "{\"code\":\"IDEMPOTENCY_KEY_PAYLOAD_MISMATCH\"}";
                    default -> "{}";
                };
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(result, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try (var route = new CatalogRegistrationRoute(database, new ObjectMapper(),
                server.getAddress().getPort(), "127.0.0.1", PROOF)) {
            var mvc = MockMvcBuilders.standaloneSetup(new Fallback()).addInterceptors(route).build();
            when(database.queryForObject(anyString(), eq(String.class))).thenReturn("LEGACY", "PAUSED");
            for (int i = 0; i < 2; i++) mvc.perform(registration()).andExpect(status().isServiceUnavailable());
            when(database.queryForObject(anyString(), eq(String.class)))
                    .thenThrow(new DataAccessResourceFailureException("internal detail"));
            mvc.perform(registration()).andExpect(status().isServiceUnavailable());
            assertThat(calls.get()).isZero();

            doReturn("RETIRED").when(database).queryForObject(anyString(), eq(String.class));
            mvc.perform(post(LISTINGS).contentType("application/json")).andExpect(status().isUnauthorized());
            mvc.perform(registration().content(" ".repeat(65_537))).andExpect(status().isPayloadTooLarge());
            mvc.perform(registration().header("Idempotency-Key", "duplicate")).andExpect(status().isBadRequest());
            assertThat(calls.get()).isZero();
            mvc.perform(registration()).andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("PENDING"))
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(OpenApiResponse.documented(LISTINGS));
            mvc.perform(get(RECEIPT).principal(() -> "alice").header("Idempotency-Key", "same-key"))
                    .andExpect(status().isOk()).andExpect(OpenApiResponse.documented(RECEIPT));
            receiptCode.set(404);
            mvc.perform(get(RECEIPT).principal(() -> "alice").header("Idempotency-Key", "same-key"))
                    .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"));
            mvc.perform(post(UPLOAD).principal(() -> "alice").contentType("application/json").content("{}"))
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.uploadId").value(ID));
            code.set(201);
            mvc.perform(registration()).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("SCHEDULED"))
                    .andExpect(OpenApiResponse.documented(LISTINGS));
            code.set(409);
            mvc.perform(registration()).andExpect(status().isConflict());
            code.set(307);
            mvc.perform(registration()).andExpect(status().isServiceUnavailable()).andExpect(header().doesNotExist("Location"));
            mvc.perform(post(LISTINGS + "?ignored=true").principal(() -> "alice")).andExpect(status().isBadRequest());
            mvc.perform(get("/api/v1/auctions/demo")).andExpect(status().isNoContent());
            server.stop(0);
            mvc.perform(registration()).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("LISTING_REGISTRATION_UNAVAILABLE"));
        } finally {
            server.stop(0);
        }
    }

    @Test void refusesNonLoopbackIngress() {
        assertThatThrownBy(() -> new CatalogRegistrationRoute(mock(JdbcTemplate.class), new ObjectMapper(),
                8082, "0.0.0.0", PROOF)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CatalogRegistrationRoute(mock(JdbcTemplate.class), new ObjectMapper(),
                8082, "127.0.0.1", "")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void onlyExplicitLocalProfileRegistersStatusEndpoint() throws Exception {
        for (String[] profiles : new String[][] {
                {"local", "catalog-creation"}, {"local", "catalog-creation", "catalog-cutover", "verification"},
                {"local", "catalog-creation", "catalog-cutover", "msk"},
                {"local", "catalog-creation", "catalog-cutover"}
        }) {
            try (var context = new AnnotationConfigWebApplicationContext()) {
                context.setServletContext(new MockServletContext());
                context.getEnvironment().setActiveProfiles(profiles);
                TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context, "server.address=127.0.0.1",
                        "bidflow.catalog.cutover-secret=" + PROOF);
                context.register(Mvc.class, CatalogRegistrationRoute.class);
                context.refresh();
                var mvc = MockMvcBuilders.webAppContextSetup(context).build();
                var response = mvc
                        .perform(get(RECEIPT).principal(() -> "alice").header("Idempotency-Key", "same-key"));
                if (profiles.length == 3 && profiles[2].equals("catalog-cutover")) {
                    response.andExpect(status().isServiceUnavailable())
                            .andExpect(jsonPath("$.code").value("LISTING_REGISTRATION_UNAVAILABLE"));
                    mvc.perform(get(CutoverProof.RETIREMENT_PATH)).andExpect(status().isUnauthorized());
                    mvc.perform(get(CutoverProof.RETIREMENT_PATH).header(CutoverProof.HEADER, "wrong").principal(() -> "alice"))
                            .andExpect(status().isUnauthorized());
                    mvc.perform(get(CutoverProof.RETIREMENT_PATH).header(CutoverProof.HEADER, PROOF))
                            .andExpect(status().isServiceUnavailable());
                    doReturn("RETIRED").when(context.getBean(JdbcTemplate.class)).queryForObject(anyString(), eq(String.class));
                    mvc.perform(get(CutoverProof.RETIREMENT_PATH).header(CutoverProof.HEADER, PROOF))
                            .andExpect(status().isNoContent()).andExpect(header().string("Cache-Control", "no-store"));
                    mvc.perform(get(CutoverProof.RETIREMENT_PATH).header(CutoverProof.HEADER, PROOF, PROOF))
                            .andExpect(status().isUnauthorized());
                } else response.andExpect(status().isNotFound());
            }
        }
    }

    @Configuration
    @EnableWebMvc
    static class Mvc {
        @Bean JdbcTemplate database() { return mock(JdbcTemplate.class); }
        @Bean ObjectMapper mapper() { return new ObjectMapper(); }
    }

    private static MockHttpServletRequestBuilder registration() {
        return post(LISTINGS).principal(() -> "alice").header("Idempotency-Key", "same-key")
                .header(CutoverProof.HEADER, "not-forwarded")
                .header("Authorization", "not-forwarded").header("Cookie", "not-forwarded")
                .contentType("application/json").content("{}");
    }

    @RestController
    static class Fallback {
        @PostMapping({LISTINGS, UPLOAD}) void post() { throw new AssertionError("legacy fallback invoked"); }
        @GetMapping(RECEIPT) void status() { throw new AssertionError("legacy fallback invoked"); }
        @GetMapping("/api/v1/auctions/demo")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        void detail() { }
    }
}
