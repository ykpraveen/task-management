package com.example.notifications.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Inbox reads and read state, always scoped to the recipient (T092/T094). Current task
 * authorization is applied by the API layer on top of these reads.
 */
public class NotificationRepository {

    private static final String COLUMNS = "id, source_event_id, recipient_id, task_id, type, created_at, read_at";

    private final JdbcTemplate jdbc;

    public NotificationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The recipient's newest notifications first, at most {@code limit}. */
    public List<Notification> inbox(UUID recipientId, int limit) {
        return page(recipientId, false, null, limit);
    }

    /** A keyset position in the newest-first inbox order. */
    public record Position(Instant createdAt, long id) {
    }

    /**
     * The recipient's entries strictly after {@code after} (null for the first page) in newest-first
     * order, optionally unread only, at most {@code limit}.
     */
    public List<Notification> page(UUID recipientId, boolean unreadOnly, Position after, int limit) {
        List<Object> args = new ArrayList<>(List.of(recipientId));
        StringBuilder sql = new StringBuilder("select " + COLUMNS + " from notification.notification where recipient_id = ?");
        if (unreadOnly) {
            sql.append(" and read_at is null");
        }
        if (after != null) {
            sql.append(" and (created_at, id) < (?, ?)");
            args.add(Timestamp.from(after.createdAt()));
            args.add(after.id());
        }
        sql.append(" order by created_at desc, id desc limit ?");
        args.add(limit);
        return jdbc.query(sql.toString(), NotificationRepository::map, args.toArray());
    }

    public long unreadCount(UUID recipientId) {
        Long count = jdbc.queryForObject(
                "select count(*) from notification.notification where recipient_id = ? and read_at is null",
                Long.class, recipientId);
        return count == null ? 0 : count;
    }

    /** Unread entries of one task for the recipient. */
    public record TaskUnread(long taskId, long count) {
    }

    /**
     * The recipient's unread counts grouped by task, for task IDs above {@code afterTaskId}, in task
     * order and at most {@code limit} tasks: lets callers walk large inboxes in bounded batches.
     */
    public List<TaskUnread> unreadByTask(UUID recipientId, long afterTaskId, int limit) {
        return jdbc.query("""
                select task_id, count(*) as unread from notification.notification
                where recipient_id = ? and read_at is null and task_id > ?
                group by task_id order by task_id limit ?
                """, (rs, i) -> new TaskUnread(rs.getLong("task_id"), rs.getLong("unread")), recipientId, afterTaskId, limit);
    }

    /** The recipient's own entry; empty for unknown IDs and other recipients' entries alike. */
    public Optional<Notification> find(UUID recipientId, long notificationId) {
        return jdbc.query("select " + COLUMNS + " from notification.notification where id = ? and recipient_id = ?",
                NotificationRepository::map, notificationId, recipientId).stream().findFirst();
    }

    /** Any entry by ID, for delivery workers only. */
    public Optional<Notification> findById(long notificationId) {
        return jdbc.query("select " + COLUMNS + " from notification.notification where id = ?",
                NotificationRepository::map, notificationId).stream().findFirst();
    }

    /**
     * Marks the recipient's own notification read; the first read time is kept. Returns false, and
     * changes nothing, for a notification that does not belong to {@code recipientId}.
     */
    public boolean markRead(UUID recipientId, long notificationId, Instant at) {
        jdbc.update("""
                update notification.notification set read_at = ?
                where id = ? and recipient_id = ? and read_at is null
                """, Timestamp.from(at), notificationId, recipientId);
        return find(recipientId, notificationId).isPresent();
    }

    private static Notification map(ResultSet rs, int row) throws SQLException {
        Timestamp readAt = rs.getTimestamp("read_at");
        return new Notification(rs.getLong("id"), rs.getLong("source_event_id"), rs.getObject("recipient_id", UUID.class),
                rs.getLong("task_id"), rs.getString("type"), rs.getTimestamp("created_at").toInstant(),
                readAt == null ? null : readAt.toInstant());
    }
}
