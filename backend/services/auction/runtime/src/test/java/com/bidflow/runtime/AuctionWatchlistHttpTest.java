package com.bidflow.runtime;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.application.auction.AuctionHistoryPosition;
import com.bidflow.application.auction.AuctionListingHistory;
import com.bidflow.application.auction.AuctionListingHistory.State;
import com.bidflow.application.auction.AuctionWatchlist;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(AuctionWatchlistController.class)
@Import(CognitoHttpSecurityConfiguration.class)
@ActiveProfiles("local")
class AuctionWatchlistHttpTest {
    private static final String ROOT = "/api/v1/me/watchlist";
    private static final UUID FIRST = UUID.randomUUID();
    private static final UUID SECOND = UUID.randomUUID();
    private static final Instant NOW = Instant.parse("2030-01-01T12:00:00Z");

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean Clock clock;
    @MockitoBean AuctionWatchlist watchlist;

    @BeforeEach
    void setup() {
        when(clock.instant()).thenReturn(NOW);
        when(decoder.decode("token-a")).thenReturn(Jwt.withTokenValue("token-a")
                .header("alg", "RS256").subject("watcher-a").build());
        when(decoder.decode("token-b")).thenReturn(Jwt.withTokenValue("token-b")
                .header("alg", "RS256").subject("watcher-b").build());
    }

    @Test
    void rejectsAnonymousAccessAndAnUnspecifiedToggle() throws Exception {
        mvc.perform(get(ROOT)).andExpect(status().isUnauthorized());
        mvc.perform(get(ROOT + "/status").param("auctionId", FIRST.toString())).andExpect(status().isUnauthorized());
        mvc.perform(patch(ROOT + "/" + FIRST).contentType(MediaType.APPLICATION_JSON).content("{\"saved\":true}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(patch(ROOT + "/" + FIRST).header("Authorization", "Bearer token-a")
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(watchlist);
    }

    @Test
    void scopesListStatusAndChangesToTheTokenSubject() throws Exception {
        when(watchlist.savedAmong("watcher-a", List.of(FIRST, SECOND))).thenReturn(Set.of(FIRST));
        when(watchlist.savedAmong("watcher-b", List.of(FIRST, SECOND))).thenReturn(Set.of());
        when(watchlist.save("watcher-a", FIRST, NOW)).thenReturn(true);
        when(watchlist.find("watcher-a", State.ACTIVE, null, NOW, 21)).thenReturn(List.of(
                new AuctionListingHistory(new AuctionHistoryPosition(NOW, FIRST), "카메라", true, State.ACTIVE,
                        12_000, null, NOW.plusSeconds(600))));

        mvc.perform(get(ROOT).param("state", "ACTIVE").header("Authorization", "Bearer token-a"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.items[0].auctionId").value(FIRST.toString()))
                .andExpect(jsonPath("$.items[0].subject").doesNotExist());
        mvc.perform(get(ROOT + "/status").param("auctionId", FIRST.toString(), SECOND.toString())
                .header("Authorization", "Bearer token-a"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.savedAuctionIds[0]").value(FIRST.toString()));
        mvc.perform(get(ROOT + "/status").param("auctionId", FIRST.toString(), SECOND.toString())
                .param("subject", "watcher-a").header("Authorization", "Bearer token-b"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.savedAuctionIds").isEmpty());
        mvc.perform(patch(ROOT + "/" + FIRST).header("Authorization", "Bearer token-a")
                .contentType(MediaType.APPLICATION_JSON).content("{\"saved\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.saved").value(true));
        mvc.perform(patch(ROOT + "/" + SECOND).header("Authorization", "Bearer token-a")
                .contentType(MediaType.APPLICATION_JSON).content("{\"saved\":true}"))
                .andExpect(status().isNotFound());
        mvc.perform(patch(ROOT + "/" + FIRST).header("Authorization", "Bearer token-b")
                .param("subject", "watcher-a").contentType(MediaType.APPLICATION_JSON).content("{\"saved\":false}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.saved").value(false));
        verify(watchlist).remove("watcher-b", FIRST);
    }
}
