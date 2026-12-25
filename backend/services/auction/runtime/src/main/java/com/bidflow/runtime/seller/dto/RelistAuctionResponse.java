package com.bidflow.runtime.seller.dto;

import java.util.List;
import java.util.UUID;

public record RelistAuctionResponse(String title, String description, String categoryId, String conditionGrade,
                                    List<UUID> imageIds) {}
