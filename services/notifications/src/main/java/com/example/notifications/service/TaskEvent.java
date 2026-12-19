package com.example.notifications.service;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The v1 task event envelope (contracts/delivery.md "Durable task events"): IDs, type, time and
 * recipient candidates only; never titles, comments, filenames, descriptions, reasons or tokens.
 *
 * @param eventId the task outbox event ID, positive
 * @param actorId null for reminders
 * @param reminder null unless the event is a due-soon or overdue reminder
 */
public record TaskEvent(
        long eventId,
        int schemaVersion,
        String eventType,
        long taskId,
        UUID actorId,
        Instant occurredAt,
        List<UUID> recipientIds,
        Reminder reminder) {

    public static final int SCHEMA_VERSION = 1;

    public TaskEvent {
        recipientIds = recipientIds == null ? null : List.copyOf(recipientIds);
    }

    /** {@code type} is {@code due_soon} or {@code overdue}. */
    public record Reminder(String type, Instant dueAt) {

        public Reminder {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(dueAt, "dueAt");
        }
    }
}
