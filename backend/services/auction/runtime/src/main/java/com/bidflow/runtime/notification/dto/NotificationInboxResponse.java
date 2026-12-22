package com.bidflow.runtime.notification.dto;

import java.util.List;

public record NotificationInboxResponse(List<NotificationEntry> items, String nextCursor) {}
