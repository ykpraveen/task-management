package com.example.notifications.delivery;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A leased {@code email} DeliveryWork row with what is needed to re-check it.
 *
 * @param notificationType the generic notification type (OpenAPI NotificationType), not the task event type
 * @param state the stored state before this lease: {@code pending}, or {@code unknown} for an
 *     ambiguous earlier submission
 * @param attemptCount attempts including the current lease
 */
public record EmailJob(
        long workId,
        long notificationId,
        UUID recipientId,
        long taskId,
        String notificationType,
        Instant occurredAt,
        long policyEpoch,
        String state,
        int attemptCount) {

    public EmailJob {
        Objects.requireNonNull(recipientId, "recipientId");
        Objects.requireNonNull(notificationType, "notificationType");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(state, "state");
    }
}
