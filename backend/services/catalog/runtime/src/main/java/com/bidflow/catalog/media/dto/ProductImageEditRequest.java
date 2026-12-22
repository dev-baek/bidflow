package com.bidflow.catalog.media.dto;

import java.util.UUID;

public record ProductImageEditRequest(UUID imageId, UUID uploadId) {}
