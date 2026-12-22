package com.bidflow.search;

import com.bidflow.searchquery.SearchListingsService;
import com.bidflow.searchquery.SearchUnavailableException;
import com.bidflow.searchquery.opensearch.OpenSearchProductSearchReader;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("local-candidate & !verification")
class CandidateSearchConfiguration {
    @Bean
    CandidateRead candidateRead(ObjectMapper mapper, @Value("${bidflow.search.endpoint}") URI endpoint,
                                @Value("${bidflow.search.candidate-directory}") String directory,
                                @Value("${server.address}") String bind) throws IOException {
        if (!"127.0.0.1".equals(bind) || !"127.0.0.1".equals(endpoint.getHost()) || !"http".equals(endpoint.getScheme())
                || endpoint.getPort() < 1 || endpoint.getPort() > 65_535 || endpoint.getRawUserInfo() != null
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                || !(endpoint.getPath().isEmpty() || endpoint.getPath().equals("/"))) {
            throw new IllegalArgumentException("Candidate Search requires local loopback endpoints");
        }
        Path location = Path.of(directory);
        if (!location.isAbsolute() || !Files.isDirectory(location, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Candidate Search requires an absolute candidate directory");
        }
        var receipt = new SearchSnapshotArtifact(mapper).json(SearchSnapshotArtifact.utf8(
                SearchSnapshotArtifact.readFile(location.resolve("candidate.json"), 64 * 1024)));
        String rawId = receipt.path("candidateId").textValue();
        if (rawId == null || rawId.length() != 36) throw new IllegalArgumentException("Invalid candidate ID");
        UUID id = UUID.fromString(rawId);
        if (!id.toString().equals(rawId) || !receipt.path("schemaVersion").isInt() || receipt.path("schemaVersion").intValue() != 1) {
            throw new IllegalArgumentException("Invalid candidate receipt");
        }
        return new CandidateRead(SearchIndex.candidate(mapper, endpoint, id), location.resolve(SearchCandidateReplay.READY));
    }

    @Bean
    SearchListingsService candidateSearchListingsService(ObjectMapper mapper, CandidateRead target) {
        return new SearchListingsService(OpenSearchProductSearchReader.forProjection((method, path, query) -> {
            if (!target.ready()) throw new SearchUnavailableException("Candidate Search not ready");
            return target.index().execute(method, path, query);
        }, mapper, target.index().readAlias()));
    }

    @Bean("searchDependencies")
    HealthIndicator candidateSearchDependencies(CandidateRead target) {
        return () -> target.ready() ? Health.up().build() : Health.down().build();
    }

    record CandidateRead(SearchIndex index, Path readyMarker) {
        boolean ready() {
            try {
                return Files.isRegularFile(readyMarker, LinkOption.NOFOLLOW_LINKS) && index.aliasesReady();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            } catch (IOException | RuntimeException unavailable) {
                return false;
            }
        }
    }
}
