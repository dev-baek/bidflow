package com.bidflow.catalog;

import java.util.UUID;

record CatalogReceipt(UUID registrationId, UUID productId, State state, UUID auctionId, String reasonCode) {
    enum State { PENDING, CREATED, REJECTED }
}
