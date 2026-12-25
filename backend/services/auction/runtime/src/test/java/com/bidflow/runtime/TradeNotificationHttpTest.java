package com.bidflow.runtime;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.adapters.persistence.JdbcAuctionNotifications;
import com.bidflow.adapters.persistence.JdbcAuctionTrades;
import com.bidflow.application.auction.AuctionHistoryPosition;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class TradeNotificationHttpTest {
    private static final UUID AUCTION = new UUID(0, 100);
    private static final Principal SELLER = () -> "seller";
    private static final Principal OUTSIDER = () -> "outsider";
    private static final Instant SOLD_AT = Instant.parse("2030-01-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(SOLD_AT.plusSeconds(60), ZoneOffset.UTC);

    @Test
    void tradeDetailAndHistoryKeepTheSameFieldsAndRejectOutsiders() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var members = mock(MemberAccounts.class);
        var trade = new JdbcAuctionTrades.Trade(AUCTION, "Camera", 12000, SOLD_AT, JdbcAuctionTrades.Role.SELLER,
                SOLD_AT.plusSeconds(1), null, null, true);
        when(jdbc.query(anyString(), ArgumentMatchers.<ResultSetExtractor<Optional<JdbcAuctionTrades.Trade>>>any(),
                eq("seller"), eq(AUCTION), eq("seller"))).thenReturn(Optional.of(trade));
        when(jdbc.query(anyString(), ArgumentMatchers.<ResultSetExtractor<Optional<JdbcAuctionTrades.Trade>>>any(),
                eq("outsider"), eq(AUCTION), eq("outsider"))).thenReturn(Optional.empty());
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<JdbcAuctionTrades.Trade>>any(),
                eq("seller"), eq("SELLER"), eq("SELLER"), eq("seller"), eq("SELLER"), eq("SELLER"),
                eq("PENDING"), eq("PENDING"), isNull(), isNull(), isNull(), eq(21))).thenReturn(List.of(trade));
        var mvc = MockMvcBuilders.standaloneSetup(new AuctionTradeController(jdbc, members, CLOCK))
                .setMessageConverters(json()).build();
        String detailPath = "/api/v1/me/auctions/" + AUCTION + "/trade";
        String detail = """
                {"auctionId":"%s","title":"Camera","finalPrice":12000,"soldAt":"%s","role":"SELLER",
                 "status":"AWAITING_OTHER","sellerConfirmedAt":"%s","buyerConfirmedAt":null,
                 "completedAt":null,"hasThumbnail":true}
                """.formatted(AUCTION, SOLD_AT, trade.sellerConfirmedAt());
        mvc.perform(get(detailPath).principal(SELLER))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json(detail, JsonCompareMode.STRICT))
                .andExpect(OpenApiResponse.documented("/api/v1/me/auctions/{auctionId}/trade"));
        mvc.perform(get("/api/v1/me/trades").principal(SELLER).param("role", "SELLER").param("state", "PENDING"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("{\"items\":[" + detail + "],\"nextCursor\":null}", JsonCompareMode.STRICT))
                .andExpect(OpenApiResponse.documented("/api/v1/me/trades"));
        mvc.perform(patch(detailPath + "/confirmation").principal(OUTSIDER))
                .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("{\"code\":\"TRADE_NOT_FOUND\"}", JsonCompareMode.STRICT))
                .andExpect(OpenApiResponse.documented("/api/v1/me/auctions/{auctionId}/trade/confirmation"));
        verifyNoInteractions(members);
    }

    @Test
    void notificationsKeepTheirPageCursorAndReadContracts() throws Exception {
        var notifications = mock(JdbcAuctionNotifications.class);
        List<JdbcAuctionNotifications.Entry> entries = IntStream.rangeClosed(1, 21)
                .mapToObj(i -> new JdbcAuctionNotifications.Entry(new UUID(0, i), AUCTION, "Camera", "TRADE_COMPLETED",
                        SOLD_AT.minusSeconds(i), null, null)).toList();
        when(notifications.find("seller", null, null, 21)).thenReturn(entries);
        var last = entries.get(19);
        String cursor = AuctionHistoryCursor.encode(new AuctionHistoryPosition(last.occurredAt(), last.id()));
        var finalEntry = entries.getLast();
        when(notifications.find("seller", last.occurredAt(), last.id(), 21)).thenReturn(List.of(finalEntry));
        when(notifications.hasUnread("seller")).thenReturn(true);
        when(notifications.markRead("seller", finalEntry.id(), CLOCK.instant())).thenReturn(true);
        var mvc = MockMvcBuilders.standaloneSetup(new AuctionNotificationController(notifications, CLOCK))
                .setMessageConverters(json()).build();
        String path = "/api/v1/me/notifications";
        mvc.perform(get(path).principal(SELLER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(20))
                .andExpect(jsonPath("$.nextCursor").value(cursor))
                .andExpect(OpenApiResponse.documented(path));
        mvc.perform(get(path).principal(SELLER).param("cursor", "!"))
                .andExpect(status().isBadRequest()).andExpect(OpenApiResponse.documented(path));
        mvc.perform(get(path).principal(SELLER).param("cursor", cursor))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("""
                        {"items":[{"id":"%s","auctionId":"%s","title":"Camera","kind":"TRADE_COMPLETED",
                                   "occurredAt":"%s","endsAt":null,"readAt":null}],"nextCursor":null}
                        """.formatted(finalEntry.id(), AUCTION, finalEntry.occurredAt()), JsonCompareMode.STRICT))
                .andExpect(OpenApiResponse.documented(path));
        mvc.perform(get(path + "/unread").principal(SELLER))
                .andExpect(status().isOk()).andExpect(content().json("{\"unread\":true}", JsonCompareMode.STRICT));
        mvc.perform(patch(path + "/{id}/read", finalEntry.id()).principal(SELLER)).andExpect(status().isNoContent());
        mvc.perform(patch(path + "/{id}/read", finalEntry.id()).principal(OUTSIDER)).andExpect(status().isNotFound());
    }

    private static MappingJackson2HttpMessageConverter json() {
        return new MappingJackson2HttpMessageConverter(new ObjectMapper().findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS));
    }
}
