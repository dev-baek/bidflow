package com.bidflow.catalog.registration.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ListingRegistrationResponse(
        UUID registrationId, UUID productId, String state, UUID auctionId, String reasonCode) {}
