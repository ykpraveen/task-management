package com.example.tasks.delivery;

import java.time.Instant;
import java.util.Objects;

/** The reminder part of an outbox event: which reminder, for which deadline instant. */
public record Reminder(ReminderType type, Instant dueAt) {

    public Reminder {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(dueAt, "dueAt");
    }
}
