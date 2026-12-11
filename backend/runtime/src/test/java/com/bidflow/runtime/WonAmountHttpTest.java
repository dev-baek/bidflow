package com.bidflow.runtime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.application.bid.BidRequestIdempotencyService;
import com.bidflow.application.bid.OwnAuctionBidForbiddenException;
import com.bidflow.application.listing.ListingRegistrationResult;
import com.bidflow.application.listing.ListingRegistrationService;
import com.bidflow.application.listing.ListingRegistrationUnavailableException;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class WonAmountHttpTest {
    private static final UUID AUCTION = UUID.randomUUID();
    private final BidRequestIdempotencyService bids = mock(BidRequestIdempotencyService.class);
    private final ListingRegistrationService listings = mock(ListingRegistrationService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new BidRequestController(bids),
            new ListingController(listings, UUID::randomUUID, Clock.systemUTC())).build();

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "9", "1000000001", "10.0", "1e1", "\"10\"", "9223372036854775808"})
    void validatesTheJsonIntegerBeforeCallingEitherService(String raw) throws Exception {
        for (String kind : new String[]{"DIRECT", "AUTO_MAX"}) {
            mvc.perform(post("/api/v1/auctions/{auctionId}/bid-requests", AUCTION)
                    .principal(() -> "buyer").header("Idempotency-Key", "request").contentType("application/json")
                    .content("{\"bidKind\":\"" + kind + "\"" + field("amount", raw) + "}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_WON_AMOUNT"));
        }
        mvc.perform(post("/api/v1/listings").principal(() -> "seller").header("Idempotency-Key", "request")
                .contentType("application/json").content("{\"images\":[]" + field("startingPrice", raw) + "}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_WON_AMOUNT"));
        verifyNoInteractions(bids, listings);
    }

    @ParameterizedTest
    @ValueSource(longs = {10L, 999_999_999L, 1_000_000_000L})
    void handsSupportedValuesToBothServicesWithoutRounding(long amount) throws Exception {
        when(bids.receive(anyString(), anyString(), anyString(), any())).thenReturn(UUID.randomUUID());
        when(listings.register(any(), anyString(), any(), any()))
                .thenReturn(new ListingRegistrationResult(UUID.randomUUID(), AUCTION, "SCHEDULED"));
        for (String kind : new String[]{"DIRECT", "AUTO_MAX"}) {
            mvc.perform(post("/api/v1/auctions/{auctionId}/bid-requests", AUCTION)
                    .principal(() -> "buyer").header("Idempotency-Key", "request").contentType("application/json")
                    .content("{\"bidKind\":\"" + kind + "\"" + field("amount", Long.toString(amount)) + "}"))
                    .andExpect(status().isAccepted());
            verify(bids).receive(anyString(), anyString(), anyString(), argThat(c -> c.amount() == amount && c.bidKind().equals(kind)));
        }
        mvc.perform(post("/api/v1/listings").principal(() -> "seller").header("Idempotency-Key", "request")
                .contentType("application/json").content("""
                        {"images":[],"title":"상품","description":"테스트용 상품 설명","categoryId":"DIGITAL",
                         "conditionGrade":"GOOD","startsAt":"2030-01-01T12:00:00Z","endsAt":"2030-01-01T13:00:00Z",
                         "startingPrice":%d}
                        """.formatted(amount)))
                .andExpect(status().isCreated());
        verify(listings).register(argThat(c -> c.startingPrice() == amount), anyString(), any(), any());
    }

    private static String field(String name, String raw) {
        return raw.isEmpty() ? "" : ",\"" + name + "\":" + raw;
    }

    @Test
    void ownAuctionDenialIsNotReportedAsReceipt() throws Exception {
        when(bids.receive(anyString(), anyString(), anyString(), any())).thenThrow(new OwnAuctionBidForbiddenException());
        mvc.perform(post("/api/v1/auctions/{auctionId}/bid-requests", AUCTION)
                .principal(() -> "seller").header("Idempotency-Key", "request").contentType("application/json")
                .content("""
                        {"bidKind":"DIRECT","amount":12000}
                        """))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("OWN_AUCTION_BID_FORBIDDEN"))
                .andExpect(jsonPath("$.bidRequestId").doesNotExist());
    }

    @Test
    void fencedRegistrationReturnsNonCacheableServiceUnavailable() throws Exception {
        when(listings.register(any(), anyString(), any(), any())).thenThrow(new ListingRegistrationUnavailableException(null));
        mvc.perform(post("/api/v1/listings").principal(() -> "seller").header("Idempotency-Key", "request")
                .contentType("application/json").content("""
                        {"title":"상품","description":"테스트용 상품 설명","categoryId":"DIGITAL","conditionGrade":"GOOD",
                         "startingPrice":10,"startsAt":"2030-01-01T12:00:00Z","endsAt":"2030-01-01T13:00:00Z","images":[]}
                        """))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("LISTING_REGISTRATION_UNAVAILABLE"));
    }
}
