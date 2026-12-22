package com.bidflow.application.storage;

import java.net.URI;
import java.util.Optional;

public interface ObjectStorage {
    PresignedUpload presignUpload(PresignUploadCommand command);

    Optional<StoredObject> headObject(String objectKey);

    URI presignRead(String objectKey);

    default void copyListingImage(String sourceKey, String destinationKey) {
        throw new UnsupportedOperationException("image copying is unavailable");
    }

    /** An optional list-only derivative; empty means the original is still used. */
    default Optional<String> createListingThumbnail(StoredObject original) { return Optional.empty(); }
}
