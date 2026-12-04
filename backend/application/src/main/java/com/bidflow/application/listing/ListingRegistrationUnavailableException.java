package com.bidflow.application.listing;

public final class ListingRegistrationUnavailableException extends RuntimeException {
    public ListingRegistrationUnavailableException(Throwable cause) {
        super("listing registration is temporarily unavailable", cause);
    }
}
