package com.bidflow.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.application.listing.CutoverProof;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AwsCatalogRegistrationRouteTest {
    private static final String REGISTRATION = AwsCatalogRegistrationHttpTest.REGISTRATION;
    private static final String RETIREMENT = AwsCatalogRegistrationHttpTest.RETIREMENT;
    private static final String BUCKET = "bidflow-verification-123456789012-images";
    private static final String ORIGIN = "https://catalog.internal.example";
    private static final String ID = "af393ec5-c813-4144-bc8e-506b2cee2b71";

    @Test void failsClosedForMissingOrMixedConfiguration() {
        assertThatThrownBy(() -> CatalogRegistrationRoute.awsDestination(settings(), false)).isInstanceOf(IllegalArgumentException.class);
        for (String profile : List.of("local", "local-catalog", "catalog-cutover", "e2e")) {
            var mixed = settings();
            mixed.addActiveProfile(profile);
            assertThatThrownBy(() -> CatalogRegistrationRoute.awsDestination(mixed, true)).isInstanceOf(IllegalArgumentException.class);
        }
        for (String origin : List.of("", "http://catalog.internal.example", "https://127.0.0.1",
                ORIGIN + "/path", ORIGIN + "?query", ORIGIN + "#fragment", ORIGIN + ":8080")) {
            var invalid = settings().withProperty("bidflow.catalog.aws-origin", origin);
            assertThatThrownBy(() -> CatalogRegistrationRoute.awsDestination(invalid, true)).isInstanceOf(IllegalArgumentException.class);
        }
        var sameProof = settings().withProperty("bidflow.catalog.aws-retirement-proof", REGISTRATION);
        assertThatThrownBy(() -> CatalogRegistrationRoute.awsDestination(sameProof, true)).isInstanceOf(IllegalArgumentException.class);
        var noBucket = settings().withProperty("bidflow.catalog.aws-images-bucket", "");
        assertThatThrownBy(() -> CatalogRegistrationRoute.awsDestination(noBucket, true)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test @SuppressWarnings("unchecked")
    void forwardsOnlyTheJwtSubjectAndValidatesTheAwsUploadContract() throws Exception {
        var db = mock(JdbcTemplate.class);
        var client = mock(HttpClient.class);
        var reply = (HttpResponse<byte[]>) mock(HttpResponse.class);
        var latest = new AtomicReference<HttpRequest>();
        when(client.sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenAnswer(invocation -> {
                    latest.set(invocation.getArgument(0));
                    return CompletableFuture.completedFuture(reply);
                });
        String keyPath = "/products/seller/" + ID;
        String s3Host = BUCKET + ".s3.ap-northeast-1.amazonaws.com";
        var jwt = new JwtAuthenticationToken(Jwt.withTokenValue("signed-test-token").header("alg", "RS256")
                .subject("seller").build(), List.of(), "different-display-name");
        String upload = "/api/v1/uploads/presign";
        try (var route = new CatalogRegistrationRoute(db, new ObjectMapper(),
                CatalogRegistrationRoute.awsDestination(settings(), true), client)) {
            var mvc = MockMvcBuilders.standaloneSetup(new LocalCatalogRegistrationRouteTest.Fallback())
                    .addInterceptors(route).build();
            mvc.perform(post(upload).principal(() -> "not-a-jwt").contentType("application/json").content("{}"))
                    .andExpect(status().isUnauthorized());
            when(db.queryForObject(anyString(), eq(Boolean.class))).thenReturn(false, false)
                    .thenThrow(new DataAccessResourceFailureException("fixture")).thenReturn(true);
            for (int i = 0; i < 3; i++) mvc.perform(post(upload).principal(jwt).contentType("application/json").content("{}"))
                    .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"));
            verifyNoInteractions(client);
            when(reply.statusCode()).thenReturn(201);
            when(reply.body()).thenReturn(uploadReply("https://" + s3Host + keyPath + "?fixture=1", "*"));
            mvc.perform(post(upload).principal(jwt).contentType("application/json").content("{}")
                            .header("X-Actor-Id", "untrusted-request-value")
                            .header(CutoverProof.HEADER, RETIREMENT).header("Authorization", "Bearer browser").header("Cookie", "test"))
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.requiredHeaders.If-None-Match").value("*"));
            var request = latest.get();
            assertThat(request.uri().toString()).isEqualTo(ORIGIN + upload);
            assertThat(request.headers().allValues("X-Actor-Id")).containsExactly("seller");
            assertThat(request.headers().allValues(CutoverProof.HEADER)).containsExactly(REGISTRATION);
            assertThat(request.headers().allValues("Authorization")).isEmpty();
            assertThat(request.headers().allValues("Cookie")).isEmpty();

            for (byte[] bad : List.of(uploadReply("https://other.example" + keyPath + "?fixture=1", "*"),
                    uploadReply("https://" + s3Host + "/different-object?fixture=1", "*"),
                    uploadReply("https://" + s3Host + keyPath + "?fixture=1", "wrong"))) {
                when(reply.body()).thenReturn(bad);
                mvc.perform(post(upload).principal(jwt).contentType("application/json").content("{}"))
                        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.uploadUrl").doesNotExist());
            }
            when(reply.statusCode()).thenReturn(202);
            when(reply.body()).thenReturn("""
                    {"registrationId":"%s","productId":"%s","state":"PENDING"}
                    """.formatted(ID, ID).getBytes(StandardCharsets.UTF_8));
            mvc.perform(post("/api/v1/listings").principal(jwt).header("Idempotency-Key", "same-key")
                    .contentType("application/json").content("{}")).andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.state").value("PENDING"));
            assertThat(latest.get().headers().allValues("Idempotency-Key")).containsExactly("same-key");
            // An incident hold stops new writes without hiding receipts already recorded.
            when(db.queryForObject(anyString(), eq(Boolean.class))).thenReturn(false);
            var lastWrite = latest.get();
            mvc.perform(post("/api/v1/listings").principal(jwt).header("Idempotency-Key", "held-key")
                            .contentType("application/json").content("{}"))
                    .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"));
            assertThat(latest.get()).isSameAs(lastWrite);
            when(db.queryForObject(anyString(), eq(String.class))).thenReturn("RETIRED");
            when(reply.statusCode()).thenReturn(404);
            mvc.perform(get("/api/v1/me/listing-registration").principal(jwt).header("Idempotency-Key", "same-key"))
                    .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"));
            assertThat(latest.get().headers().allValues("Idempotency-Key")).containsExactly("same-key");
        }
    }

    @Test void readOnlyModeRefusesWriteRoutesAndReverseProofWithoutCallingEitherService() throws Exception {
        var env = settings();
        env.setActiveProfiles("verification", "catalog-aws");
        var db = mock(JdbcTemplate.class);
        var client = mock(HttpClient.class);
        var jwt = new JwtAuthenticationToken(Jwt.withTokenValue("signed-test-token").header("alg", "RS256")
                .subject("seller").build(), List.of());
        try (var route = new CatalogRegistrationRoute(db, new ObjectMapper(),
                CatalogRegistrationRoute.awsDestination(env, true), client)) {
            var mvc = MockMvcBuilders.standaloneSetup(new LocalCatalogRegistrationRouteTest.Fallback())
                    .addInterceptors(route).build();
            mvc.perform(post("/api/v1/listings").principal(jwt).header("Idempotency-Key", "same-key")
                            .contentType("application/json").content("{}"))
                    .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"));
            var proof = new MockHttpServletRequest();
            proof.addHeader(CutoverProof.HEADER, RETIREMENT);
            assertThat(route.retirement(proof).getStatusCode().value()).isEqualTo(503);
            verifyNoInteractions(client, db);
        }
        env.addActiveProfile("catalog-aws-events");
        assertThatThrownBy(() -> CatalogRegistrationRoute.awsDestination(env, true)).isInstanceOf(IllegalArgumentException.class);
    }

    private static MockEnvironment settings() {
        var env = new MockEnvironment().withProperty("bidflow.catalog.aws-origin", ORIGIN)
                .withProperty("bidflow.catalog.aws-images-bucket", BUCKET)
                .withProperty("bidflow.catalog.aws-registration-proof", REGISTRATION)
                .withProperty("bidflow.catalog.aws-retirement-proof", RETIREMENT);
        env.setActiveProfiles("verification", "catalog-aws", "catalog-aws-events", "msk");
        return env;
    }

    private static byte[] uploadReply(String url, String condition) {
        return """
                {"uploadId":"%s","objectKey":"products/seller/%s","uploadUrl":"%s",
                 "requiredHeaders":{"Content-Type":"image/jpeg","If-None-Match":"%s"},"expiresAt":"2030-01-01T00:00:00Z"}
                """.formatted(ID, ID, url, condition).getBytes(StandardCharsets.UTF_8);
    }
}
