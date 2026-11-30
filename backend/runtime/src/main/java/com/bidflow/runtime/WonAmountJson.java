package com.bidflow.runtime;

import com.bidflow.domain.bid.WonAmount;
import com.fasterxml.jackson.databind.JsonNode;

final class WonAmountJson {
    private WonAmountJson() {}

    static long read(JsonNode value) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) throw new WonAmount.Invalid();
        return WonAmount.require(value.longValue());
    }
}
