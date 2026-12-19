package com.example.notifications.service;

import java.util.Map;
import java.util.UUID;

/**
 * The outcome to acknowledge to the task API: one entry per original recipient.
 *
 * @param replayed true when the event had been consumed before and the stored outcomes are returned
 */
public record ConsumeResult(long eventId, Map<UUID, RecipientOutcome> outcomes, boolean replayed) {

    public ConsumeResult {
        outcomes = Map.copyOf(outcomes);
    }
}
