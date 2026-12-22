package com.bidflow.catalog.media.dto;

import java.util.UUID;

public record StageProductRevisionRequest(String seller, UUID previous, UUID revision, ProductEditRequest edit) {}
