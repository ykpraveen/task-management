package com.example.notifications.persistence;

import java.time.Instant;

/**
 * A row of {@code notification.delivery_work} (data-model.md, DeliveryWork).
 *
 * @param channel {@code realtime_hint} or {@code email}
 * @param state {@code pending|leased|sent|failed|suppressed|unknown}
 */
public record DeliveryWork(
        long id,
        long notificationId,
        String channel,
        String state,
        String idempotencyKey,
        String claimToken,
        Instant leaseUntil,
        int attemptCount,
        long policyEpoch) {
}
