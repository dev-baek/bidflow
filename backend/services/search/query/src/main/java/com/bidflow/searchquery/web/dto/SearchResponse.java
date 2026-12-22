package com.bidflow.searchquery.web.dto;

import java.util.List;

public record SearchResponse(List<SearchResultEntry> items, String nextCursor) {}
