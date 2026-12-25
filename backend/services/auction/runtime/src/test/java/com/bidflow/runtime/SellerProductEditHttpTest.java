package com.bidflow.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.adapters.persistence.JdbcSellerAuctions;
import com.bidflow.adapters.persistence.JdbcSellerAuctions.Photo;
import com.bidflow.adapters.persistence.JdbcSellerAuctions.Result;
import com.bidflow.application.auction.SellerProductEdit;
import com.bidflow.application.storage.ObjectStorage;
import com.bidflow.application.storage.StoredObject;
import com.bidflow.domain.listing.Auction;
import com.bidflow.domain.listing.AuctionStatus;
import com.bidflow.domain.listing.ProductStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class SellerProductEditHttpTest {
    private static final UUID AUCTION = new UUID(0, 1);
    private static final UUID PRODUCT = new UUID(0, 2);
    private static final UUID EXISTING_IMAGE = new UUID(0, 3);
    private static final UUID UPLOAD = new UUID(0, 4);
    private static final UUID PREVIOUS_REVISION = new UUID(0, 5);
    private static final Instant NOW = Instant.parse("2030-01-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String DESCRIPTION = "New camera description";
    private static final String PATH = "/api/v1/me/sales/{auctionId}/product";

    private final JdbcSellerAuctions auctions = mock(JdbcSellerAuctions.class);
    private final MemberAccounts members = mock(MemberAccounts.class);
    private final CatalogPublicAuctionRoute catalog = mock(CatalogPublicAuctionRoute.class);
    private final ObjectStorage storage = mock(ObjectStorage.class);
    private final SellerProductEditUseCase useCase = new SellerProductEditUseCase(
            auctions, members, CLOCK, Optional.of(catalog), storage);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
            new SellerAuctionController(auctions, useCase, members, CLOCK, Optional.of(catalog), storage)).build();

    @Test
    void legacyEditKeepsPhotoOrderAndWritesOnlyInsideTheMemberTrade() throws Exception {
        when(auctions.find(AUCTION, "seller")).thenReturn(Optional.of(entry(false, NOW.plusSeconds(60))));
        var existing = new Photo(EXISTING_IMAGE, "existing-key");
        when(auctions.photos(PRODUCT)).thenReturn(List.of(existing));
        String key = "products/seller/" + UPLOAD;
        when(storage.headObject(key)).thenReturn(Optional.of(new StoredObject(key, "image/jpeg", 200)));
        allowLockedWrite();
        when(auctions.updateProduct(eq(AUCTION), eq("seller"), eq(2L), eq(DESCRIPTION), any(), isNull(), any()))
                .thenReturn(Result.OK);

        mvc.perform(edit("2", """
                [{"uploadId":"%s"},{"imageId":"%s"}]
                """.formatted(UPLOAD, EXISTING_IMAGE)))
                .andExpect(status().isNoContent()).andExpect(header().string("Cache-Control", "no-store"));

        var order = inOrder(members, auctions, storage);
        order.verify(auctions).find(AUCTION, "seller");
        order.verify(members).checkTrade("seller");
        order.verify(auctions).photos(PRODUCT);
        order.verify(storage).headObject(key);
        order.verify(members).trade(eq("seller"), any());
        var photos = ArgumentCaptor.<List<Photo>>captor();
        order.verify(auctions).updateProduct(eq(AUCTION), eq("seller"), eq(2L), eq(DESCRIPTION), photos.capture(),
                isNull(), any());
        assertThat(photos.getValue()).extracting(Photo::objectKey).containsExactly(key, existing.objectKey());
        verifyNoInteractions(catalog);
    }

    @Test
    void catalogStagesTheSameRevisionBeforeLockAndReturnsTheFinalWriteConflict() throws Exception {
        when(auctions.find(AUCTION, "seller")).thenReturn(Optional.of(entry(true, NOW.plusSeconds(60))));
        allowLockedWrite();
        when(auctions.updateProduct(eq(AUCTION), eq("seller"), eq(2L), eq(DESCRIPTION), eq(List.of()), any(UUID.class), any()))
                .thenReturn(Result.VERSION_MISMATCH);

        mvc.perform(edit("2", existingImage())).andExpect(status().isConflict())
                .andExpect(content().json("{\"code\":\"AUCTION_VERSION_MISMATCH\"}", JsonCompareMode.STRICT))
                .andExpect(OpenApiResponse.documented(PATH));

        var order = inOrder(members, catalog, auctions);
        order.verify(members).checkTrade("seller");
        var revision = ArgumentCaptor.forClass(UUID.class);
        order.verify(catalog).stage(eq(AUCTION), eq("seller"), eq(PREVIOUS_REVISION), revision.capture(),
                eq(new SellerProductEdit(DESCRIPTION, List.of(new SellerProductEdit.Image(EXISTING_IMAGE, null)))));
        assertThat(revision.getValue()).isNotNull().isNotEqualTo(PREVIOUS_REVISION);
        order.verify(members).trade(eq("seller"), any());
        order.verify(auctions).updateProduct(eq(AUCTION), eq("seller"), eq(2L), eq(DESCRIPTION), eq(List.of()),
                eq(revision.getValue()), any());
        verifyNoInteractions(storage);
    }

    @Test
    void rejectsInvalidVersionMissingSellerClosedEditWindowAndStaleVersionBeforeMediaWork() throws Exception {
        mvc.perform(edit("\"2\"", existingImage())).andExpect(status().isBadRequest())
                .andExpect(content().json("{\"code\":\"INVALID_AUCTION_VERSION\"}", JsonCompareMode.STRICT));
        verifyNoInteractions(auctions);
        when(auctions.find(AUCTION, "seller")).thenReturn(Optional.empty())
                .thenReturn(Optional.of(entry(true, NOW)))
                .thenReturn(Optional.of(entry(true, NOW.plusSeconds(60))));
        mvc.perform(edit("2", existingImage())).andExpect(status().isNotFound())
                .andExpect(content().json("{\"code\":\"AUCTION_NOT_FOUND\"}", JsonCompareMode.STRICT));
        mvc.perform(edit("2", existingImage())).andExpect(status().isConflict())
                .andExpect(content().json("{\"code\":\"AUCTION_NOT_EDITABLE\"}", JsonCompareMode.STRICT));
        mvc.perform(edit("1", existingImage())).andExpect(status().isConflict())
                .andExpect(content().json("{\"code\":\"AUCTION_VERSION_MISMATCH\"}", JsonCompareMode.STRICT));
        verifyNoInteractions(members, catalog, storage);
    }

    @Test
    void nullImageListAndNullImageEntryReturnTheProductEditError() throws Exception {
        when(auctions.find(AUCTION, "seller")).thenReturn(Optional.of(entry(true, NOW.plusSeconds(60))));

        for (String images : List.of("null", "[null]")) {
            mvc.perform(edit("2", images)).andExpect(status().isBadRequest())
                    .andExpect(content().json("{\"code\":\"INVALID_PRODUCT_EDIT\"}", JsonCompareMode.STRICT));
        }
        verifyNoInteractions(catalog, storage);
    }

    @Test
    void catalogFailureDoesNotEnterTheMemberTrade() throws Exception {
        when(auctions.find(AUCTION, "seller")).thenReturn(Optional.of(entry(true, NOW.plusSeconds(60))));
        doThrow(new CatalogPublicAuctionRoute.Unavailable()).when(catalog)
                .stage(eq(AUCTION), eq("seller"), eq(PREVIOUS_REVISION), any(UUID.class), any());
        mvc.perform(edit("2", existingImage())).andExpect(status().isServiceUnavailable())
                .andExpect(content().json("{\"code\":\"PRODUCT_MEDIA_UNAVAILABLE\"}", JsonCompareMode.STRICT));
        verify(members).checkTrade("seller");
        verifyNoMoreInteractions(members);
    }

    private void allowLockedWrite() {
        when(members.trade(eq("seller"), ArgumentMatchers.<Supplier<Result>>any()))
                .thenAnswer(call -> call.<Supplier<Result>>getArgument(1).get());
    }

    private static JdbcSellerAuctions.Entry entry(boolean catalogMedia, Instant startsAt) {
        var auction = new Auction(AUCTION, PRODUCT, "seller", AuctionStatus.SCHEDULED, 1000, 1000,
                startsAt, startsAt.plusSeconds(600), 2);
        return new JdbcSellerAuctions.Entry(auction, "Camera", null, ProductStatus.PUBLISHED,
                catalogMedia, catalogMedia, catalogMedia ? PREVIOUS_REVISION : null, null);
    }

    private static String existingImage() {
        return "[{\"imageId\":\"" + EXISTING_IMAGE + "\"}]";
    }

    private static MockHttpServletRequestBuilder edit(String version, String images) {
        return patch(PATH, AUCTION).principal(() -> "seller").contentType("application/json")
                .content("""
                        {"version":%s,"description":"%s","images":%s}
                        """.formatted(version, DESCRIPTION, images));
    }
}
