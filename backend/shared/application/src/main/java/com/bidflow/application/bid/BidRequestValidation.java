package com.bidflow.application.bid;
import com.bidflow.domain.bid.WonAmount;
public final class BidRequestValidation {
    private BidRequestValidation() {}
    public static BidKind validate(BidRequestCommand command) {
        WonAmount.require(command.amount());
        if (command.auctionId() == null) throw new IllegalArgumentException("invalid bid request");
        try { return BidKind.valueOf(command.bidKind()); }
        catch (Exception exception) { throw new IllegalArgumentException("invalid bid kind", exception); }
    }
}
