package com.example.notifications.taskapi;

import java.util.Objects;
import java.util.UUID;

/** One {@code {taskId,userId}} pair of the task-owned authorization check; no task content. */
public record AccessCheck(long taskId, UUID userId) {

    public AccessCheck {
        if (taskId <= 0) {
            throw new IllegalArgumentException("taskId must be positive");
        }
        Objects.requireNonNull(userId, "userId");
    }
}
