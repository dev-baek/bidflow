package com.bidflow.runtime;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.adapters.persistence.JdbcBidRequestRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PrivateBidRequestResultHttpTest {
    private static final String PATH = "/api/v1/bid-requests/{id}";
    private static final String BY_KEY = "/api/v1/me/auctions/{id}/bid-request";
    private final JdbcBidRequestRepository requests = mock(JdbcBidRequestRepository.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new PrivateBidRequestResultController(requests)).build();

    @Test
    void returnsTheOwnersResultWithoutCachingOrExposingAnotherRequest() throws Exception {
        var id = UUID.randomUUID();
        var auction = UUID.randomUUID();
        when(requests.findResultForBidder(id, "buyer")).thenReturn(Optional.of(
                new JdbcBidRequestRepository.BidRequestResult(id, auction, "REJECTED", "BID_TOO_LOW")));
        mvc.perform(get(PATH, id).principal(() -> "buyer"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("""
                        {"bidRequestId":"%s","auctionId":"%s","status":"REJECTED","reason":"BID_TOO_LOW"}
                        """.formatted(id, auction), JsonCompareMode.STRICT));
        for (var hiddenId : new UUID[]{id, UUID.randomUUID()}) {
            mvc.perform(get(PATH, hiddenId).principal(() -> "other"))
                    .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(content().string(""));
        }
    }

    @Test
    void rejectsAnAnonymousLookupWithoutReadingTheDatabase() throws Exception {
        mvc.perform(get(PATH, UUID.randomUUID())).andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(requests);
    }

    @Test
    void recoversByKeyOnlyForTheAuthenticatedAuctionAndOwner() throws Exception {
        var auction = UUID.randomUUID();
        var id = UUID.randomUUID();
        var key = UUID.randomUUID().toString();
        mvc.perform(get(BY_KEY, auction).header("Idempotency-Key", key)).andExpect(status().isUnauthorized());
        verifyNoInteractions(requests);
        when(requests.findResultForBidderByKey(auction, "buyer", key)).thenReturn(Optional.of(
                new JdbcBidRequestRepository.BidRequestResult(id, auction, "RECEIVED", null)));

        mvc.perform(get(BY_KEY, auction).principal(() -> "buyer").header("Idempotency-Key", key))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("""
                        {"bidRequestId":"%s","auctionId":"%s","status":"RECEIVED","reason":null}
                        """.formatted(id, auction), JsonCompareMode.STRICT));
        mvc.perform(get(BY_KEY, auction).principal(() -> "other").header("Idempotency-Key", key))
                .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get(BY_KEY, UUID.randomUUID()).principal(() -> "buyer").header("Idempotency-Key", key))
                .andExpect(status().isNotFound());
    }
}
