package com.bidflow.runtime;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
class LocalSearchRoute implements HandlerInterceptor, WebMvcConfigurer {
    private static final String PATH = "/api/v1/listings/search";
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final ObjectReader JSON = new ObjectMapper().readerFor(JsonNode.class)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final String mode;
    private final URI target;
    private final HttpClient client;

    LocalSearchRoute(@Value("${bidflow.search.route:legacy}") String mode,
                     @Value("${bidflow.search.candidate-port:8081}") int port, Environment environment) {
        boolean local = environment.acceptsProfiles(Profiles.of("local & !verification"));
        if (!List.of("legacy", "candidate", "unavailable").contains(mode)
                || (!mode.equals("legacy") && !local)) {
            throw new IllegalArgumentException("Search route override requires local profile");
        }
        String legacyConsumer = environment.getProperty("bidflow.search.legacy-consumer-enabled", "true");
        if (!legacyConsumer.equals("true") && !(legacyConsumer.equals("false") && local && !mode.equals("legacy"))) {
            throw new IllegalArgumentException("Legacy search consumer can only stop for a local candidate or unavailable route");
        }
        if (mode.equals("candidate") && (port < 1 || port > 65_535)) throw new IllegalArgumentException("Invalid local Search port");
        this.mode = mode;
        target = mode.equals("candidate") ? URI.create("http://127.0.0.1:" + port + PATH) : null;
        client = target == null ? null : HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY).build();
    }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        if (!mode.equals("legacy")) registry.addInterceptor(this).addPathPatterns(PATH);
    }

    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (mode.equals("legacy") || !"GET".equals(request.getMethod())
                || !request.getRequestURI().equals(request.getContextPath() + PATH)) return true;
        if (target != null) {
            String query = request.getQueryString();
            final URI destination;
            try {
                destination = query == null ? target : URI.create(target + "?" + query);
                if (destination.getRawFragment() != null) throw new IllegalArgumentException();
            } catch (IllegalArgumentException invalidQuery) {
                error(response, 400, "INVALID_SEARCH_QUERY");
                return false;
            }
            var upstream = fetch(destination);
            if (upstream != null && upstream.statusCode() == 400) {
                error(response, 400, "INVALID_SEARCH_QUERY");
                return false;
            }
            if (upstream != null && upstream.statusCode() == 200 && searchResponse(upstream.body())) {
                response.setContentType("application/json");
                response.getOutputStream().write(upstream.body());
                return false;
            }
        }
        error(response, 503, "SEARCH_UNAVAILABLE");
        return false;
    }

    private HttpResponse<byte[]> fetch(URI destination) {
        // Construct a new request; do not copy caller headers or use a cookie handler.
        var outgoing = HttpRequest.newBuilder(destination).GET().timeout(TIMEOUT).header("Accept", "application/json").build();
        var pending = client.sendAsync(outgoing, info -> info.statusCode() == 200
                ? new LimitedBody() : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            return pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException failure) {
            return null;
        } finally {
            pending.cancel(true);
        }
    }

    private static boolean searchResponse(byte[] bytes) {
        try {
            JsonNode body = JSON.readValue(bytes);
            return body != null && body.isObject() && body.size() == 2 && body.path("items").isArray()
                    && (body.path("nextCursor").isNull() || body.path("nextCursor").isTextual());
        } catch (IOException invalid) {
            return false;
        }
    }

    private static void error(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"code\":\"" + code + "\"}");
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long size;

        @Override public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) size += buffer.remaining();
            if (size > 1_048_576) {
                subscription.cancel();
                delegate.onError(new IOException("Search response too large"));
            } else {
                delegate.onNext(buffers);
            }
        }
        @Override public void onError(Throwable failure) { delegate.onError(failure); }
        @Override public void onComplete() { delegate.onComplete(); }
    }
}
