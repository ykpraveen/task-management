package com.example.tasks.persistence;

import static com.example.tasks.persistence.JdbcTaskRepository.timestamp;

import com.example.tasks.domain.OutboxEvent;
import java.sql.PreparedStatement;
import java.sql.Types;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Inserts notification hand-off rows into {@code task.task_outbox} as {@code pending}. */
@Repository
public class JdbcTaskOutboxRepository implements TaskOutboxRepository {

    private final JdbcTemplate jdbc;

    public JdbcTaskOutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public OutboxEvent insert(OutboxEvent event) {
        if (event.eventId() != null) {
            throw new IllegalArgumentException("a new outbox event has no ID");
        }
        Long id = jdbc.query(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    insert into task.task_outbox (task_id, event_type, schema_version, actor_id, recipient_ids,
                        created_at, available_at)
                    values (?, ?, ?, ?, ?, ?, ?)
                    returning event_id
                    """);
            ps.setLong(1, event.taskId());
            ps.setString(2, event.eventType());
            ps.setInt(3, event.schemaVersion());
            ps.setObject(4, event.actorId(), Types.OTHER);
            ps.setArray(5, connection.createArrayOf("uuid", event.recipientIds().toArray()));
            ps.setObject(6, timestamp(event.createdAt()));
            ps.setObject(7, timestamp(event.availableAt()));
            return ps;
        }, rs -> rs.next() ? rs.getLong(1) : null);
        return event.withEventId(id);
    }
}
