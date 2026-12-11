package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcProductSearchDocumentSource;
import com.bidflow.adapters.search.OpenSearchProductDocumentWriter;
import com.bidflow.application.search.ProductSearchDocumentSource;
import com.bidflow.application.search.ProductSearchDocumentWriter;
import com.bidflow.application.search.SearchIndexingService;
import com.bidflow.searchquery.ProductSearchReader;
import com.bidflow.searchquery.SearchListingsService;
import com.bidflow.searchquery.opensearch.AwsOpenSearchTransport;
import com.bidflow.searchquery.opensearch.OpenSearchProductSearchReader;
import com.bidflow.searchquery.opensearch.OpenSearchTransport;
import com.bidflow.searchquery.web.SearchController;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;

@Configuration
@Profile("!search-aws")
@Import(SearchController.class)
class SearchConfiguration {
    @Bean ProductSearchDocumentSource productSearchDocumentSource(JdbcTemplate jdbc) { return new JdbcProductSearchDocumentSource(jdbc); }
    @Bean OpenSearchTransport openSearchTransport(@Value("${bidflow.search.mode}") String mode,
                                                  @Value("${bidflow.search.endpoint}") String localEndpoint,
                                                  @Value("${bidflow.search.aws-endpoint}") String managedEndpoint,
                                                  @Value("${bidflow.search.aws-region}") String region) {
        return switch (mode) {
            case "local" -> OpenSearchTransport.local(HttpClient.newHttpClient(), URI.create(localEndpoint));
            case "aws" -> AwsOpenSearchTransport.create(managedEndpoint, region);
            default -> throw new IllegalArgumentException("Unknown OpenSearch mode.");
        };
    }
    @Bean ProductSearchDocumentWriter productSearchDocumentWriter(OpenSearchTransport transport) {
        return new OpenSearchProductDocumentWriter(transport);
    }
    @Bean SearchIndexingService searchIndexingService(ProductSearchDocumentSource source, ProductSearchDocumentWriter writer) {
        return new SearchIndexingService(source, writer);
    }
    @Bean ProductSearchReader productSearchReader(OpenSearchTransport transport, ObjectMapper objectMapper, Clock clock) {
        return new OpenSearchProductSearchReader(transport, objectMapper, clock);
    }
    @Bean SearchListingsService searchListingsService(ProductSearchReader reader) { return new SearchListingsService(reader); }
}
