package com.bidflow.application.auction;

import com.bidflow.application.storage.ObjectStorage;
import com.bidflow.application.storage.ProductImagePolicy;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

public record SellerProductEdit(String description, List<Image> images) {
    public record Image(UUID imageId, UUID uploadId) {}

    public String validatedDescription() {
        String text = description == null ? "" : description.strip();
        if (text.length() < 10 || text.length() > 5000 || images == null ||
                images.isEmpty() || images.size() > 10 || images.stream().anyMatch(
                    image -> image == null || (image.imageId() == null) == (image.uploadId() == null)) ||
                new HashSet<>(images).size() != images.size()) throw new IllegalArgumentException("invalid product edit");
        return text;
    }

    public static String uploadKey(String seller, UUID uploadId, ObjectStorage storage) {
        String key = key(seller, uploadId);
        if (storage.headObject(key).filter(ProductImagePolicy::accepts).isEmpty()) {
            throw new IllegalArgumentException("image upload is unavailable");
        }
        return key;
    }

    public static String key(String seller, UUID id) {
        if (!seller.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("invalid seller");
        return "products/" + seller + "/" + id;
    }
}
