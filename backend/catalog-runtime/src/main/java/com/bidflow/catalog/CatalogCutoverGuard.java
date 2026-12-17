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
import org.springframework.core.env.Environment;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile({"catalog-cutover", "catalog-aws"})
final class CatalogCutoverGuard implements AutoCloseable {
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private final CutoverProof proof;
    private final HttpClient client;
    private final HttpRequest check;
    private final boolean aws;
    private final boolean allowWrites;

    CatalogCutoverGuard(Environment env) {
        aws = env.matchesProfiles("catalog-aws");
        allowWrites = !aws || env.matchesProfiles("catalog-aws-events & msk");
        CutoverProof retirementProof;
        URI origin;
        if (aws) {
            if (!env.matchesProfiles("verification") || env.matchesProfiles("local", "local-catalog", "e2e", "catalog-cutover")) {
                throw new IllegalArgumentException("AWS Catalog requires verification without local profiles");
            }
            origin = CutoverProof.httpsOrigin(env.getProperty("bidflow.catalog.aws-auction-origin", ""));
            proof = new CutoverProof(env.getProperty("bidflow.catalog.aws-registration-proof", ""));
            retirementProof = new CutoverProof(env.getProperty("bidflow.catalog.aws-retirement-proof", ""));
            if (proof.outbound().equals(retirementProof.outbound())) {
                throw new IllegalArgumentException("AWS Catalog proofs must differ");
            }
        } else {
            proof = new CutoverProof(env.getProperty("bidflow.catalog.cutover-secret", ""));
            retirementProof = proof;
            int port = env.getProperty("bidflow.catalog.auction-port", Integer.class, 8080);
            if (port < 1 || port > 65_535) throw new IllegalArgumentException("Invalid local Auction port");
            origin = URI.create("http://127.0.0.1:" + port);
        }
        check = HttpRequest.newBuilder(origin.resolve(CutoverProof.RETIREMENT_PATH))
                .timeout(TIMEOUT).header(CutoverProof.HEADER, retirementProof.outbound()).GET().build();
        client = HttpClient.newBuilder().connectTimeout(TIMEOUT).proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    boolean aws() { return aws; }

    boolean authenticated(HttpServletRequest request) {
        return proof.matches(request.getHeaders(CutoverProof.HEADER));
    }

    void require(HttpServletRequest request, boolean write) {
        if (!authenticated(request)) {
            throw new ListingRegistrationUnavailableException(null);
        }
        if (!write) return;
        if (!allowWrites) throw new ListingRegistrationUnavailableException(null);
        var pending = client.sendAsync(retirementRequest(), HttpResponse.BodyHandlers.discarding());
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

    HttpRequest retirementRequest() { return check; }

    @Override public void close() { client.shutdownNow(); }
}
