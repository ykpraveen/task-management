package com.example.tasks.delivery;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Task-owned persistence for the outbox and reminder identities. The JDBC implementation (T087,
 * T090) uses row locks ({@code for update skip locked} for claims) inside the caller's
 * transaction; the notification SQL role has no access to these tables.
 */
public interface DeliveryStore {

    /** Inserts an event without an ID and returns it with the generated ID. */
    OutboxRecord insert(OutboxRecord record);

    /** The event, locked for update, or empty if it does not exist. */
    Optional<OutboxRecord> findForUpdate(long eventId);

    /**
     * Up to {@code limit} events a worker may claim at {@code now}, locked and skipping rows locked by
     * others: pending with {@code available_at <= now}, or leased with {@code lease_until <= now}
     * (an abandoned lease). Oldest {@code available_at} first, then event ID.
     */
    List<OutboxRecord> lockClaimable(Instant now, int limit);

    /** Replaces the stored event with {@code record} (same event ID). */
    void update(OutboxRecord record);

    Optional<ReminderIdentity> findReminder(long taskId, UUID recipientId, ReminderType type, Instant dueAt);

    /** Inserts or replaces the identity with the same {@code (taskId, recipientId, type, dueAt)}. */
    void saveReminder(ReminderIdentity identity);

    /**
     * IDs of up to {@code limit} open tasks (to do, in progress or blocked) whose deadline is at or
     * before {@code horizon}, earliest deadline first.
     */
    List<Long> reminderCandidates(Instant horizon, int limit);
}
