package com.example.tasks.persistence;

import com.example.tasks.domain.OutboxEvent;

/** Notification hand-off rows in {@code task.task_outbox}, written in the announcing transaction. */
public interface TaskOutboxRepository {

    /** Inserts an event without an ID and returns it with the generated ID. */
    OutboxEvent insert(OutboxEvent event);
}
