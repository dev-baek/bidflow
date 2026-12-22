package com.bidflow.catalog;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
record CatalogReceipt(UUID registrationId, UUID productId, State state, UUID auctionId, String reasonCode) {
    enum State { PENDING, CREATED, REJECTED }
}
