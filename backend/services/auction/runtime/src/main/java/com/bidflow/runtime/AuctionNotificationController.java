package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcAuctionNotifications;
import com.bidflow.application.auction.AuctionHistoryPosition;
import com.bidflow.runtime.notification.dto.NotificationEntry;
import com.bidflow.runtime.notification.dto.NotificationInboxResponse;
import com.bidflow.runtime.notification.dto.UnreadNotificationResponse;
import java.security.Principal;
import java.time.Clock;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/me/notifications")
class AuctionNotificationController {
    private static final int PAGE_SIZE = 20;
    private final JdbcAuctionNotifications notifications;
    private final Clock clock;

    AuctionNotificationController(JdbcAuctionNotifications notifications, Clock clock) {
        this.notifications = notifications;
        this.clock = clock;
    }

    @GetMapping
    ResponseEntity<NotificationInboxResponse> list(Principal viewer, @RequestParam(required = false) String cursor) {
        AuctionHistoryPosition position;
        try {
            position = cursor == null ? null : AuctionHistoryCursor.decode(cursor);
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }
        var rows = notifications.find(viewer.getName(), position == null ? null : position.createdAt(),
                position == null ? null : position.auctionId(), PAGE_SIZE + 1);
        boolean more = rows.size() > PAGE_SIZE;
        var items = more ? rows.subList(0, PAGE_SIZE) : rows;
        var next = more ? AuctionHistoryCursor.encode(new AuctionHistoryPosition(items.getLast().occurredAt(), items.getLast().id())) : null;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new NotificationInboxResponse(items.stream().map(AuctionNotificationController::toEntry).toList(), next));
    }

    @GetMapping("/unread")
    ResponseEntity<UnreadNotificationResponse> unread(Principal viewer) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new UnreadNotificationResponse(notifications.hasUnread(viewer.getName())));
    }

    @PatchMapping("/{id}/read")
    ResponseEntity<Void> read(Principal viewer, @PathVariable UUID id) {
        int status = notifications.markRead(viewer.getName(), id, clock.instant()) ? 204 : 404;
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }

    private static NotificationEntry toEntry(JdbcAuctionNotifications.Entry row) {
        return new NotificationEntry(row.id(), row.auctionId(), row.title(), row.kind(), row.occurredAt(), row.endsAt(), row.readAt());
    }
}
