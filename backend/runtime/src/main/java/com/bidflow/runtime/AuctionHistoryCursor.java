package com.bidflow.runtime;

import com.bidflow.application.auction.AuctionHistoryPosition;
import java.time.Instant;
import java.util.UUID;

final class AuctionHistoryCursor {
    private AuctionHistoryCursor() {}

    static String encode(AuctionHistoryPosition position) {
        return position.createdAt() + "~" + position.auctionId();
    }

    static AuctionHistoryPosition decode(String cursor) {
        if (cursor.length() > 80) throw new IllegalArgumentException("Invalid history cursor");
        String[] parts = cursor.split("~", -1);
        if (parts.length != 2) throw new IllegalArgumentException("Invalid history cursor");
        var position = new AuctionHistoryPosition(Instant.parse(parts[0]), UUID.fromString(parts[1]));
        if (!encode(position).equals(cursor) || !parts[0].matches("[0-9]{4}-.*")) {
            throw new IllegalArgumentException("Invalid history cursor");
        }
        return position;
    }
}
