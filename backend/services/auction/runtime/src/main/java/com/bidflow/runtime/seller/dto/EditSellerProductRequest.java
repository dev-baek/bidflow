package com.bidflow.runtime.seller.dto;

import com.bidflow.application.auction.SellerProductEdit;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

public record EditSellerProductRequest(JsonNode version, String description, List<SellerProductImageRequest> images) {
    public SellerProductEdit toEdit() {
        List<SellerProductEdit.Image> editedImages = images == null ? null : images.stream()
                .map(image -> image == null ? null : new SellerProductEdit.Image(image.imageId(), image.uploadId()))
                .toList();
        return new SellerProductEdit(description, editedImages);
    }
}
