package com.bidflow.runtime;

import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.application.auction.AuctionDetailSnapshot;
import com.bidflow.application.auction.AuctionDetailSnapshotReader;
import com.bidflow.application.auction.PrivateAuctionOutcome;
import com.bidflow.application.auction.PrivateAuctionOutcomeReader;
import com.bidflow.application.auction.PublicAuctionImages;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest({AuctionDetailController.class, PrivateAuctionOutcomeController.class, PublicAuctionImagesController.class})
@Import(CognitoHttpSecurityConfiguration.class)
@ActiveProfiles("local")
class PrivateAuctionOutcomeHttpTest {
    private static final UUID AUCTION_ID = UUID.randomUUID();
    private static final String PUBLIC = "/api/v1/auctions/" + AUCTION_ID;
    private static final String PRIVATE = "/api/v1/me/auctions/" + AUCTION_ID + "/outcome";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;

    @BeforeEach
    void authenticatedMembers() {
        when(decoder.decode("bidder-a-token")).thenReturn(Jwt.withTokenValue("bidder-a-token").header("alg", "RS256").subject("bidder-a").build());
        when(decoder.decode("bidder-b-token")).thenReturn(Jwt.withTokenValue("bidder-b-token").header("alg", "RS256").subject("bidder-b").build());
    }
    @MockitoBean AuctionDetailSnapshotReader snapshots;
    @MockitoBean PrivateAuctionOutcomeReader outcomes;
    @MockitoBean PublicAuctionImages images;
    @MockitoBean Clock clock;

    @Test
    void permitsPublicImageGetWithoutProvidingAnActorOrAuthorizationHeader() throws Exception {
        when(images.thumbnail(AUCTION_ID)).thenReturn(Optional.of(URI.create("https://storage.example.test/read")));

        mvc.perform(get(PUBLIC + "/images/thumbnail"))
                .andExpect(status().isTemporaryRedirect())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://storage.example.test/read"));
    }

    @Test
    void rejectsAnonymousLookupWithoutMakingPublicDetailPrivate() throws Exception {
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T12:36:00.123456Z"));
        when(snapshots.findByAuctionId(AUCTION_ID)).thenReturn(Optional.of(new AuctionDetailSnapshot(
                AUCTION_ID, "카메라", false, 21_000, Instant.parse("2030-01-01T12:20:00Z"),
                Instant.parse("2030-01-01T12:35:00Z"), "ENDED", 3, "SOLD", 21_000L, 10_000, 2, null, false)));

        mvc.perform(get(PRIVATE)).andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                .andExpect(OpenApiResponse.documented("/api/v1/me/auctions/{auctionId}/outcome"));
        mvc.perform(get(PUBLIC)).andExpect(status().isOk())
                .andExpect(OpenApiResponse.documentedPublic("/api/v1/auctions/{auctionId}"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.startsAt").value("2030-01-01T12:20:00Z"))
                .andExpect(jsonPath("$.serverTime").value("2030-01-01T12:36:00.123456Z"))
                .andExpect(jsonPath("$.outcome").value("SOLD"))
                .andExpect(jsonPath("$.startingPrice").value(10_000))
                .andExpect(jsonPath("$.acceptedBidCount").value(2))
                .andExpect(jsonPath("$.thumbnailObjectKey").doesNotExist())
                .andExpect(jsonPath("$.winnerId").doesNotExist())
                .andExpect(jsonPath("$.privateOutcome").doesNotExist());
    }

    @Test
    void readsOnlyTheAuthenticatedViewerAndDisallowsCaching() throws Exception {
        when(outcomes.findForViewer(AUCTION_ID, "bidder-a")).thenReturn(Optional.of(PrivateAuctionOutcome.WON));
        when(outcomes.findForViewer(AUCTION_ID, "bidder-b")).thenReturn(Optional.of(PrivateAuctionOutcome.LOST));

        mvc.perform(get(PRIVATE).header("Authorization", "Bearer bidder-a-token"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().json("{\"auctionId\":\"" + AUCTION_ID + "\",\"outcome\":\"WON\"}", JsonCompareMode.STRICT));
        mvc.perform(get(PRIVATE).header("Authorization", "Bearer bidder-b-token").queryParam("bidderId", "bidder-a"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"auctionId\":\"" + AUCTION_ID + "\",\"outcome\":\"LOST\"}", JsonCompareMode.STRICT));
    }

    @Test
    void returnsNotFoundAndDisallowsCachingForAuthenticatedViewer() throws Exception {
        when(outcomes.findForViewer(AUCTION_ID, "bidder-a")).thenReturn(Optional.empty());
        mvc.perform(get(PRIVATE).header("Authorization", "Bearer bidder-a-token"))
                .andExpect(status().isNotFound())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.code").value("AUCTION_NOT_FOUND"));
    }
}
