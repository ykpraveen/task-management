package com.example.notifications.taskapi;

import com.example.notifications.service.TaskEvent;
import java.time.Instant;
import java.util.Objects;

/** A leased outbox event: the v1 envelope plus its fencing token and lease expiry. */
public record ClaimedEvent(TaskEvent event, String claimToken, Instant leaseUntil) {

    public ClaimedEvent {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(claimToken, "claimToken");
        Objects.requireNonNull(leaseUntil, "leaseUntil");
    }
}
