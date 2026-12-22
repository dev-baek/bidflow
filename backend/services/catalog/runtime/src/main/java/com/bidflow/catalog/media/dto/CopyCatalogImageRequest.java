package com.bidflow.catalog.media.dto;

import java.util.UUID;

public record CopyCatalogImageRequest(String seller, UUID revision, UUID imageId, UUID uploadId, String legacySource) {}
