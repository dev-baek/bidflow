package com.bidflow.application.listing;

/** Internal Auction-to-Catalog account withdrawal contract. */
public final class CatalogWithdrawalContract {
    public static final String FREEZE = "/internal/v1/member-withdrawal/freeze";
    public static final String THAW = "/internal/v1/member-withdrawal/thaw";
    public static final String VERSION = "X-BidFlow-Withdrawal-Version";

    private CatalogWithdrawalContract() {}
}
