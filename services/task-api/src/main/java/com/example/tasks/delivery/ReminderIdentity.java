package com.example.tasks.delivery;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A row of {@code task.reminder_identity}: unique {@code (task_id, recipient_id, reminder_type,
 * due_at)} (data-model.md, ReminderIdentity). Never deleted on reschedule, removal, reassignment
 * or reopening, so restoring a deadline cannot duplicate a delivered reminder.
 *
 * @param eventId the outbox event currently carrying this reminder
 * @param processedAt when the consumer acknowledged it; null while outstanding
 * @param outcome DELIVERED (never generated again), SUPPRESSED (may be requeued with a new event
 *     when it becomes applicable again) or null while outstanding
 */
public record ReminderIdentity(
        long taskId,
        UUID recipientId,
        ReminderType type,
        Instant dueAt,
        long eventId,
        Instant processedAt,
        RecipientOutcome outcome) {

    public ReminderIdentity {
        Objects.requireNonNull(recipientId, "recipientId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(dueAt, "dueAt");
    }
}
