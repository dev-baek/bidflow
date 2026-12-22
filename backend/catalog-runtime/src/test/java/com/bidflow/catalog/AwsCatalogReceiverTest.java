package com.bidflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.application.listing.CutoverProof;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AwsCatalogReceiverTest {
    private static final String FORWARD = "ab".repeat(32);
    private static final String REVERSE = "cd".repeat(32);
    private static final String ORIGIN = "https://auction.internal.example";
    private static final UUID AUCTION = UUID.fromString("af393ec5-c813-4144-bc8e-506b2cee2b71");
    private static final String IMAGES = "/internal/v1/auctions/" + AUCTION + "/images";
    private static final String STATUS = "/api/v1/me/listing-registration";
    private static final String UPLOAD = "/api/v1/uploads/presign";
    private static final String LISTINGS = "/api/v1/listings";

    @Test void awsProfileRegistersTheReceiverGuard() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(settings());
            context.register(CatalogCutoverGuard.class);
            context.refresh();
            assertThat(context.getBeansOfType(CatalogCutoverGuard.class)).hasSize(1);
        }
    }

    @Test void acceptsReadsWithForwardProofAndBuildsOnlyTheConfiguredReverseRequest() {
        try (var guard = new CatalogCutoverGuard(settings())) {
            var request = guard.retirementRequest();
            assertThat(request.uri().toString()).isEqualTo(ORIGIN + CutoverProof.RETIREMENT_PATH);
            assertThat(request.method()).isEqualTo("GET");
            assertThat(request.headers().allValues(CutoverProof.HEADER)).containsExactly(REVERSE);
            var inbound = new MockHttpServletRequest();
            inbound.addHeader(CutoverProof.HEADER, FORWARD);
            assertThatCode(() -> guard.require(inbound, false)).doesNotThrowAnyException();
        }
    }

    @Test void blocksUntrustedCatalogCallsBeforeAccessingImagesOrRegistration() throws Exception {
        try (var guard = new CatalogCutoverGuard(settings())) {
            // None of these rejected requests should reach JDBC or the object signer.
            var mvc = MockMvcBuilders.standaloneSetup(new CatalogController(null, null, Optional.of(guard)),
                    new CatalogImagesController(null, Optional.of(guard))).build();
            for (String path : List.of(IMAGES, IMAGES + "/thumbnail", IMAGES + "/" + AUCTION, "/internal/v1/auctions/" + AUCTION + "/product", STATUS)) {
                mvc.perform(get(path).header("X-Actor-Id", "seller").header("Idempotency-Key", "same-key")
                                .header("Authorization", "Bearer fixture"))
                        .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"));
                mvc.perform(get(path).header("X-Actor-Id", "seller").header("Idempotency-Key", "same-key")
                                .header(CutoverProof.HEADER, FORWARD, FORWARD))
                        .andExpect(status().isServiceUnavailable());
            }
            for (String path : List.of(UPLOAD, LISTINGS, "/internal/v1/auctions/" + AUCTION + "/product-revisions",
                    "/internal/v1/auctions/" + AUCTION + "/image-copies")) {
                mvc.perform(post(path).header("X-Actor-Id", "seller").header("Idempotency-Key", "same-key")
                                .header(CutoverProof.HEADER, REVERSE).contentType("application/json").content("{}"))
                        .andExpect(status().isServiceUnavailable());
            }
            mvc.perform(get(STATUS).header("X-Actor-Id", "seller", "other")
                            .header("Idempotency-Key", "same-key").header(CutoverProof.HEADER, FORWARD))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test void rejectsMixedModesAndMissingOrEqualProofs() {
        for (String profile : List.of("local", "e2e", "local-catalog", "catalog-cutover")) {
            var env = settings();
            env.addActiveProfile(profile);
            assertThatThrownBy(() -> new CatalogCutoverGuard(env)).isInstanceOf(IllegalArgumentException.class);
        }
        for (String proof : List.of("", FORWARD)) {
            var env = settings().withProperty("bidflow.catalog.aws-retirement-proof", proof);
            assertThatThrownBy(() -> new CatalogCutoverGuard(env)).isInstanceOf(IllegalArgumentException.class);
        }
        var badOrigin = settings().withProperty("bidflow.catalog.aws-auction-origin", ORIGIN + "/not-an-origin");
        assertThatThrownBy(() -> new CatalogCutoverGuard(badOrigin)).isInstanceOf(IllegalArgumentException.class);
    }

    static MockEnvironment settings() {
        var env = new MockEnvironment().withProperty("bidflow.catalog.aws-auction-origin", ORIGIN)
                .withProperty("bidflow.catalog.aws-registration-proof", FORWARD)
                .withProperty("bidflow.catalog.aws-retirement-proof", REVERSE);
        env.setActiveProfiles("verification", "catalog-aws");
        return env;
    }
}
