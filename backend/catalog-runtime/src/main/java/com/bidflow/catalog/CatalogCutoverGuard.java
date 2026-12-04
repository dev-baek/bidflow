package com.bidflow.catalog;

import com.bidflow.application.listing.CutoverProof;
import com.bidflow.application.listing.ListingRegistrationUnavailableException;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("catalog-cutover")
final class CatalogCutoverGuard implements AutoCloseable {
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private final CutoverProof proof;
    private final HttpClient client;
    private final HttpRequest check;

    CatalogCutoverGuard(@Value("${bidflow.catalog.cutover-secret:}") String secret,
                        @Value("${bidflow.catalog.auction-port:8080}") int port) {
        proof = new CutoverProof(secret);
        if (port < 1 || port > 65_535) throw new IllegalArgumentException("Invalid local Auction port");
        check = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + CutoverProof.RETIREMENT_PATH))
                .timeout(TIMEOUT).header(CutoverProof.HEADER, proof.outbound()).GET().build();
        client = HttpClient.newBuilder().connectTimeout(TIMEOUT).proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    void require(HttpServletRequest request, boolean write) {
        if (!proof.matches(request.getHeaders(CutoverProof.HEADER))) {
            throw new ListingRegistrationUnavailableException(null);
        }
        if (!write) return;
        var pending = client.sendAsync(check, HttpResponse.BodyHandlers.discarding());
        try {
            if (pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).statusCode() != 204) {
                throw new ListingRegistrationUnavailableException(null);
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new ListingRegistrationUnavailableException(failure);
        } catch (ExecutionException | TimeoutException failure) {
            throw new ListingRegistrationUnavailableException(failure);
        } finally {
            pending.cancel(true);
        }
    }

    @Override public void close() { client.shutdownNow(); }
}
