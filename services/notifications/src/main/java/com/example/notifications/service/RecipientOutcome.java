package com.example.notifications.service;

/** Per-recipient result of consuming an event, retained and replayed on redelivery. */
public enum RecipientOutcome {
    DELIVERED,
    SUPPRESSED
}
