package com.bidflow.runtime.trade.dto;

import java.util.List;

public record TradeHistoryResponse(List<TradeDetailsResponse> items, String nextCursor) {}
