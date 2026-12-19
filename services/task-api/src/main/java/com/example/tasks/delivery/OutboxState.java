package com.example.tasks.delivery;

/** {@code task.task_outbox.state} (data-model.md, TaskOutbox). */
public enum OutboxState {
    PENDING,
    LEASED,
    ACKNOWLEDGED,
    FAILED
}
