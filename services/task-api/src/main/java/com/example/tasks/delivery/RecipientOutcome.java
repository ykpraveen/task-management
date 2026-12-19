package com.example.tasks.delivery;

/**
 * What the consumer did for one recipient of an event, reported with the acknowledgment.
 * Suppression is not delivery: a suppressed reminder may become eligible again.
 */
public enum RecipientOutcome {
    DELIVERED,
    SUPPRESSED
}
