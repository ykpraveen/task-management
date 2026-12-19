package com.example.tasks.delivery;

/**
 * Deadline reminder kinds (spec User Story 4, scenarios 3 and 4). Due-soon goes to the current
 * assignee from 24 hours before the deadline until it passes; overdue goes to each current
 * participant once the deadline has passed. They are separate reminder identities.
 */
public enum ReminderType {
    DUE_SOON("due_soon"),
    OVERDUE("overdue");

    private final String wireValue;

    ReminderType(String wireValue) {
        this.wireValue = wireValue;
    }

    /** The value used in the outbox {@code event_type}, the reminder identity and the envelope. */
    public String wireValue() {
        return wireValue;
    }
}
