package com.bidflow.runtime;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.application.auction.MyBidHistoryReader;
import com.bidflow.application.auction.MyBidHistoryReader.Entry;
import com.bidflow.application.auction.AuctionHistoryPosition;
import com.bidflow.application.auction.MyBidHistoryReader.State;
import com.bidflow.application.bid.BidKind;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(MyBidHistoryController.class)
@Import(CognitoHttpSecurityConfiguration.class)
@ActiveProfiles("local")
class MyBidHistoryHttpTest {
    private static final String PATH = "/api/v1/me/bids";
    private static final Instant NOW = Instant.parse("2030-01-01T12:00:00Z");
    private static final Instant ENDS_AT = NOW.plusSeconds(600);

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean Clock clock;
    @MockitoBean MyBidHistoryReader history;

    @BeforeEach
    void setup() {
        when(clock.instant()).thenReturn(NOW);
        when(decoder.decode("token-a")).thenReturn(Jwt.withTokenValue("token-a")
                .header("alg", "RS256").subject("bidder-a").build());
        when(decoder.decode("token-b")).thenReturn(Jwt.withTokenValue("token-b")
                .header("alg", "RS256").subject("bidder-b").build());
    }

    @Test
    void rejectsAnonymousAndInvalidFiltersOrCursorsBeforeReadingHistory() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).header("Authorization", "Bearer token-a").param("state", "unknown"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_BID_HISTORY_QUERY"));
        mvc.perform(get(PATH).header("Authorization", "Bearer token-a").param("cursor", "bad"))
                .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(history);
    }

    @Test
    void paginatesWithLastVisibleEntryAndUsesOnlyAuthenticatedSubject() throws Exception {
        List<Entry> rows = IntStream.range(0, 21).mapToObj(this::entry).toList();
        AuctionHistoryPosition position = rows.get(19).position();
        String cursor = position.createdAt() + "~" + position.auctionId();
        when(history.find("bidder-a", State.LEADING, null, NOW, 21)).thenReturn(rows);
        when(history.find("bidder-a", State.LEADING, position, NOW, 21)).thenReturn(List.of(rows.getLast()));
        when(history.find("bidder-b", State.LEADING, null, NOW, 21)).thenReturn(List.of());

        mvc.perform(get(PATH).header("Authorization", "Bearer token-a").param("state", "LEADING"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.items.length()").value(20)).andExpect(jsonPath("$.nextCursor").value(cursor));
        mvc.perform(get(PATH).header("Authorization", "Bearer token-a").param("state", "LEADING").param("cursor", cursor))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"items":[{"auctionId":"%s","title":"카메라","hasThumbnail":true,"state":"LEADING","lastBidKind":"AUTO_MAX",
                          "lastSubmittedAmount":25000,"currentPrice":18000,"finalPrice":null,"endsAt":"%s"}],
                         "nextCursor":null}
                        """.formatted(rows.getLast().position().auctionId(), ENDS_AT), JsonCompareMode.STRICT));
        mvc.perform(get(PATH).header("Authorization", "Bearer token-b").param("state", "LEADING").param("bidderId", "bidder-a"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
    }

    private Entry entry(int index) {
        return new Entry(new AuctionHistoryPosition(NOW.minusSeconds(index), new UUID(0, index)), "카메라", true,
                State.LEADING, BidKind.AUTO_MAX, 25_000, 18_000, null, ENDS_AT);
    }
}
