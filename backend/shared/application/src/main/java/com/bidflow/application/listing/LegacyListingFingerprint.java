package com.bidflow.application.listing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class LegacyListingFingerprint {
    private LegacyListingFingerprint() { }

    public static String hash(ListingRegistrationCommand command) {
        String value = String.join("|", command.title().trim(), command.description().trim(), command.categoryId(),
                command.conditionGrade(), Long.toString(command.startingPrice()), command.startsAt().toString(),
                command.endsAt().toString(), command.uploadIds().toString());
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
