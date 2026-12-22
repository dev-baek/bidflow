package com.bidflow.searchquery.web;

import com.bidflow.searchquery.InvalidSearchQueryException;
import com.bidflow.searchquery.SearchListingsQuery;
import com.bidflow.searchquery.SearchListingsService;
import com.bidflow.searchquery.SearchSort;
import com.bidflow.searchquery.SearchUnavailableException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/listings/search")
public class SearchController {
    private final SearchListingsService service;

    public SearchController(SearchListingsService service) {
        this.service = service;
    }

    @GetMapping
    SearchResponse search(@RequestParam(name = "q", defaultValue = "") String q,
                          @RequestParam(name = "categoryId", required = false) String categoryId,
                          @RequestParam(name = "status", required = false) String status,
                          @RequestParam(name = "minPrice", required = false) Long minPrice,
                          @RequestParam(name = "maxPrice", required = false) Long maxPrice,
                          @RequestParam(name = "endsBefore", required = false) Instant endsBefore,
                          @RequestParam(name = "sort", defaultValue = "RELEVANCE") String sort,
                          @RequestParam(name = "size", defaultValue = "20") int size,
                          @RequestParam(name = "cursor", required = false) String cursor) {
        SearchSort searchSort;
        try {
            searchSort = SearchSort.valueOf(sort);
        } catch (IllegalArgumentException exception) {
            throw new InvalidSearchQueryException("invalid search sort");
        }
        var page = service.search(new SearchListingsQuery(q, Optional.ofNullable(categoryId), Optional.ofNullable(status),
                Optional.ofNullable(minPrice), Optional.ofNullable(maxPrice), Optional.ofNullable(endsBefore),
                searchSort, size, Optional.ofNullable(cursor)));
        var items = page.items().stream().map(item -> new Item(item.productId(), item.auctionId(), item.title(),
                item.categoryId(), item.hasThumbnail(), item.currentPrice(), item.status(), item.endsAt())).toList();
        return new SearchResponse(items, page.nextCursor().orElse(null));
    }

    @ExceptionHandler({InvalidSearchQueryException.class, MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ErrorResponse invalid() {
        return new ErrorResponse("INVALID_SEARCH_QUERY");
    }

    @ExceptionHandler(SearchUnavailableException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    ErrorResponse unavailable() {
        return new ErrorResponse("SEARCH_UNAVAILABLE");
    }

    record SearchResponse(List<Item> items, String nextCursor) {}
    record Item(UUID productId, UUID auctionId, String title, String categoryId, boolean hasThumbnail, long currentPrice, String status, Instant endsAt) {}
    record ErrorResponse(String code) {}
}
