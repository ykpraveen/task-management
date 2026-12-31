package com.example.notifications.persistence;

import java.time.Instant;
import java.util.UUID;

/**
 * A row of {@code notification.notification}: generic type and IDs, no task text.
 *
 * @param type the source event type; map it with {@code NotificationTypes.publicType} for clients
 */
public record Notification(
        long id,
        long sourceEventId,
        UUID recipientId,
        long taskId,
        String type,
        Instant createdAt,
        Instant readAt) {
}
