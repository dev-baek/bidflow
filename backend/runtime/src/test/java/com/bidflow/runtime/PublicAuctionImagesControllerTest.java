package com.bidflow.runtime;

import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.bidflow.application.auction.PublicAuctionImageReader;
import com.bidflow.application.auction.PublicAuctionImages;
import com.bidflow.application.listing.CutoverProof;
import com.bidflow.application.storage.ObjectStorage;
import com.bidflow.application.storage.StoredObject;
import com.bidflow.adapters.persistence.JdbcPublicAuctionImageReader;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PublicAuctionImagesControllerTest {
    private final UUID auctionId = UUID.randomUUID();
    private final UUID imageId = UUID.randomUUID();
    private final String path = "/api/v1/auctions/" + auctionId + "/images";
    private final String key = "products/seller/internal";
    private final URI signed = URI.create("https://storage.example.test/signed");
    private final PublicAuctionImageReader reader = mock(PublicAuctionImageReader.class);
    private final ObjectStorage storage = mock(ObjectStorage.class);

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(
                new PublicAuctionImagesController(new PublicAuctionImages(reader, storage), Optional.empty())).build();
    }

    @Test
    void disclosesOnlyOrderedIdsAndRedirectsToBrowserReadUrl() throws Exception {
        when(reader.findImageIds(auctionId)).thenReturn(Optional.of(List.of(imageId)));
        when(reader.findObjectKey(auctionId, imageId)).thenReturn(Optional.of(key));
        when(reader.findThumbnailObjectKey(auctionId)).thenReturn(Optional.of(key));
        when(storage.headObject(key)).thenReturn(Optional.of(new StoredObject(key, "image/png", 42)));
        when(storage.presignRead(key)).thenReturn(signed);
        var mvc = mvc();

        mvc.perform(get(path)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("{\"imageIds\":[\"" + imageId + "\"]}", JsonCompareMode.STRICT));
        for (String id : List.of(imageId.toString(), "thumbnail")) {
            mvc.perform(get(path + "/" + id)).andExpect(status().isTemporaryRedirect())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(header().string("Location", signed.toString()));
        }
    }

    @Test
    void neverSignsUnregisteredMissingOrDisallowedObjects() throws Exception {
        var mvc = mvc();
        mvc.perform(get(path)).andExpect(status().isNotFound());
        mvc.perform(get(path + "/" + imageId).param("objectKey", key)).andExpect(status().isNotFound())
                .andExpect(header().doesNotExist("Location"));
        verifyNoInteractions(storage);

        when(reader.findObjectKey(auctionId, imageId)).thenReturn(Optional.of(key));
        when(storage.headObject(key)).thenReturn(Optional.empty()).thenReturn(Optional.of(new StoredObject(key, "text/html", 42)));
        for (int i = 0; i < 2; i++) {
            mvc.perform(get(path + "/" + imageId)).andExpect(status().isNotFound())
                    .andExpect(header().doesNotExist("Location"));
        }
        verify(storage, never()).presignRead(anyString());
    }

    @Test
    void catalogPhotosKeepPublicContractAndFailWithoutLegacyFallback() throws Exception {
        var ownership = mock(JdbcPublicAuctionImageReader.class);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var response = new AtomicInteger(200);
        var signedUrl = new AtomicReference<>("http://127.0.0.1:8333/signed");
        String internal = "/internal/v1/auctions/" + auctionId + "/images";
        server.createContext(internal, exchange -> {
            boolean signedRead = !exchange.getRequestURI().getPath().equals(internal);
            int status = exchange.getRequestURI().getRawQuery() != null
                    || exchange.getRequestHeaders().containsKey("Authorization") ? 400 : response.get();
            String body = signedRead ? "{\"signedUrl\":\"" + signedUrl.get() + "\"}"
                    : "{\"imageIds\":[\"" + imageId + "\"]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.sendResponseHeaders(status, status == 200 ? bytes.length : -1);
                if (status == 200) exchange.getResponseBody().write(bytes);
            }
        });
        server.createContext("/internal/v1/auctions/" + auctionId + "/product", exchange -> {
            byte[] bytes = """
                    {"product":{"categoryId":"DIGITAL","conditionGrade":"GOOD","description":"렌즈에 사용감이 있습니다."}}
                    """.getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var route = new CatalogPublicAuctionRoute(ownership, new ObjectMapper(), server.getAddress().getPort());
        var mvc = MockMvcBuilders.standaloneSetup(
                new PublicAuctionImagesController(new PublicAuctionImages(reader, storage), Optional.of(route))).build();
        try {
            assertThat(route.product(auctionId)).contains(
                    new com.bidflow.application.auction.PublicAuctionProduct("DIGITAL", "GOOD", "렌즈에 사용감이 있습니다."));
            mvc.perform(get(path)).andExpect(status().isNotFound());
            when(ownership.isPublicCatalogAuction(auctionId)).thenReturn(true);
            mvc.perform(get(path + "?ignore=1").header("Authorization", "not-forwarded")).andExpect(status().isOk())
                    .andExpect(content().json("{\"imageIds\":[\"" + imageId + "\"]}", JsonCompareMode.STRICT));
            mvc.perform(get(path + "/thumbnail")).andExpect(status().isTemporaryRedirect())
                    .andExpect(header().string("Location", "http://127.0.0.1:8333/signed"))
                    .andExpect(header().string("Referrer-Policy", "no-referrer"))
                    .andExpect(header().string("Cache-Control", "no-store"));
            mvc.perform(get(path + "/" + imageId)).andExpect(status().isTemporaryRedirect());
            signedUrl.set("https://not-local.example/test");
            mvc.perform(get(path + "/thumbnail")).andExpect(status().isServiceUnavailable())
                    .andExpect(header().doesNotExist("Location"));
            response.set(307);
            mvc.perform(get(path)).andExpect(status().isServiceUnavailable());
            response.set(404);
            mvc.perform(get(path + "/" + imageId)).andExpect(status().isNotFound());
            response.set(503);
            mvc.perform(get(path)).andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Cache-Control", "no-store"));
            response.set(200);
            mvc.perform(get(path)).andExpect(status().isOk());
        } finally {
            server.stop(0);
        }
        try (route) {
            mvc.perform(get(path + "/thumbnail")).andExpect(status().isServiceUnavailable())
                    .andExpect(header().doesNotExist("Location"));
        }
        verifyNoInteractions(storage);
    }

    @Test
    @SuppressWarnings("unchecked")
    void awsCatalogPhotosUseInternalProofAndOnlyRedirectToTheExpectedBucket() throws Exception {
        var ownership = mock(JdbcPublicAuctionImageReader.class);
        var client = mock(HttpClient.class);
        var reply = (HttpResponse<byte[]>) mock(HttpResponse.class);
        var forwarded = new AtomicReference<HttpRequest>();
        when(client.sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenAnswer(invocation -> {
                    forwarded.set(invocation.getArgument(0));
                    return CompletableFuture.completedFuture(reply);
                });
        String origin = "https://catalog.internal.example";
        String proof = "ab".repeat(32);
        String bucketHost = "bidflow-verification-123456789012-images.s3.ap-northeast-1.amazonaws.com";
        String object = "/products/seller/" + imageId;
        String signedUrl = "https://" + bucketHost + object + "?signed=fixture";
        var destination = new CatalogRegistrationRoute.Destination(URI.create(origin), new CutoverProof(proof),
                new CutoverProof("cd".repeat(32)), bucketHost, false);
        try (var route = new CatalogPublicAuctionRoute(ownership, new ObjectMapper(), destination, client)) {
            var mvc = MockMvcBuilders.standaloneSetup(
                    new PublicAuctionImagesController(new PublicAuctionImages(reader, storage), Optional.of(route))).build();
            mvc.perform(get(path + "/thumbnail")).andExpect(status().isNotFound());
            verifyNoInteractions(client);
            when(ownership.isPublicCatalogAuction(auctionId)).thenReturn(true);
            when(reply.statusCode()).thenReturn(200);
            when(reply.body()).thenReturn(("{\"signedUrl\":\"" + signedUrl + "\"}").getBytes(StandardCharsets.UTF_8));
            mvc.perform(get(path + "/thumbnail").param("source", "ignored").header("Authorization", "Bearer untrusted")
                            .header(CutoverProof.HEADER, "ignored"))
                    .andExpect(status().isTemporaryRedirect()).andExpect(header().string("Location", signedUrl))
                    .andExpect(header().string("Cache-Control", "no-store"));
            var request = forwarded.get();
            assertThat(request.uri().toString()).isEqualTo(origin + "/internal/v1/auctions/" + auctionId + "/images/thumbnail");
            assertThat(request.headers().allValues(CutoverProof.HEADER)).containsExactly(proof);
            assertThat(request.headers().firstValue("Authorization")).isEmpty();

            for (String rejected : List.of("https://untrusted.example" + object + "?signed=fixture",
                    "https://" + bucketHost + "/unrelated/file?signed=fixture", "https://" + bucketHost + object)) {
                when(reply.body()).thenReturn(("{\"signedUrl\":\"" + rejected + "\"}").getBytes(StandardCharsets.UTF_8));
                mvc.perform(get(path + "/" + imageId)).andExpect(status().isServiceUnavailable())
                        .andExpect(header().doesNotExist("Location"));
            }
            when(reply.statusCode()).thenReturn(503);
            mvc.perform(get(path)).andExpect(status().isServiceUnavailable());
            when(reply.statusCode()).thenReturn(404);
            mvc.perform(get(path)).andExpect(status().isNotFound());
            verifyNoInteractions(storage);
        }
    }
}
