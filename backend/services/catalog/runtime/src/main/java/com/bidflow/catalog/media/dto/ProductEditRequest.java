package com.bidflow.catalog.media.dto;

import java.util.List;

public record ProductEditRequest(String description, List<ProductImageEditRequest> images) {}
