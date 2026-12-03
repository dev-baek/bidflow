package com.bidflow.event;

public final class AuctionCreationEvent {
    public static final String COMMAND_TOPIC = "auction-creation-command";
    public static final String REQUESTED = "AuctionCreationRequested";

    private AuctionCreationEvent() { }
}
