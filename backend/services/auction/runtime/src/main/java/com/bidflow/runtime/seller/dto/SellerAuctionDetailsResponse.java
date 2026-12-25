package com.bidflow.runtime.seller.dto;

import java.time.Instant;

public record SellerAuctionDetailsResponse(String title, long startingPrice, Instant startsAt, Instant endsAt, long version, boolean editable) {}
