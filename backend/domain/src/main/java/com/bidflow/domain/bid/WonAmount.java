package com.bidflow.domain.bid;

public final class WonAmount {
    public static final long MIN = 10L;
    public static final long MAX = 1_000_000_000L;

    private WonAmount() {}

    public static long require(long amount) {
        if (amount < MIN || amount > MAX) throw new Invalid();
        return amount;
    }

    public static final class Invalid extends IllegalArgumentException {
        public Invalid() { super("invalid whole-won amount"); }
    }
}
