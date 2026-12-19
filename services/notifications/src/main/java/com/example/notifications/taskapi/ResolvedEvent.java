package com.example.notifications.taskapi;

import java.util.List;
import java.util.UUID;

/**
 * The original recipients of a claimed event that are applicable now ({@code recipients}) and
 * those that are not ({@code suppressed}); together exactly the original candidates, never more.
 */
public record ResolvedEvent(long eventId, List<UUID> recipients, List<UUID> suppressed) {

    public ResolvedEvent {
        recipients = List.copyOf(recipients);
        suppressed = List.copyOf(suppressed);
    }
}
