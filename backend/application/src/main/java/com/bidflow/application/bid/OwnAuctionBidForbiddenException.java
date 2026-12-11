package com.bidflow.application.bid;

public final class OwnAuctionBidForbiddenException extends RuntimeException {
    public OwnAuctionBidForbiddenException() {
        super("Sellers cannot bid on their own auction");
    }
}
