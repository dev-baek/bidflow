package com.bidflow.runtime.bid.history.dto;

import java.util.List;

public record BidHistoryResponse(List<BidHistoryEntry> items, String nextCursor) {}
