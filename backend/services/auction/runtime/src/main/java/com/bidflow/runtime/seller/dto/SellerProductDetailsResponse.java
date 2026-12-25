package com.bidflow.runtime.seller.dto;

import java.util.List;
import java.util.UUID;

public record SellerProductDetailsResponse(long version, String description, List<UUID> imageIds) {}
