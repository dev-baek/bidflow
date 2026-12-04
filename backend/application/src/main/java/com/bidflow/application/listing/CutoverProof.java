package com.bidflow.application.listing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Enumeration;

public final class CutoverProof {
    public static final String HEADER = "X-BidFlow-Cutover-Proof";
    public static final String RETIREMENT_PATH = "/internal/v1/listing-cutover/retirement";
    private final String secret;
    private final byte[] bytes;

    public CutoverProof(String secret) {
        if (!secret.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Catalog cutover requires a dedicated 64-character lowercase hexadecimal secret");
        }
        this.secret = secret;
        bytes = secret.getBytes(StandardCharsets.US_ASCII);
    }

    public String outbound() { return secret; }

    public boolean matches(Enumeration<String> headers) {
        if (headers == null || !headers.hasMoreElements()) return false;
        String candidate = headers.nextElement();
        return !headers.hasMoreElements() && candidate.length() == bytes.length
                && candidate.chars().allMatch(c -> c < 128)
                && MessageDigest.isEqual(bytes, candidate.getBytes(StandardCharsets.US_ASCII));
    }
}
