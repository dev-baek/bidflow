package com.bidflow.catalog.registration.dto;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record PresignUploadResponse(
        UUID uploadId, String objectKey, String uploadUrl, Map<String, String> requiredHeaders, Instant expiresAt) {}
