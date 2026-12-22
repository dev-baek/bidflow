package com.bidflow.catalog.registration.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;

public record CreateListingRequest(
        String title,
        String description,
        String categoryId,
        String conditionGrade,
        JsonNode startingPrice,
        Instant startsAt,
        Instant endsAt,
        List<ListingImageRequest> images) {}
