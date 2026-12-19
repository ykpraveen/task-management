package com.example.notifications.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Inbox reads and read state, always scoped to the recipient (T092/T094). Current task
 * authorization is applied by the API layer on top of these reads.
 */
public class NotificationRepository {

    private final JdbcTemplate jdbc;

    public NotificationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The recipient's newest notifications first, at most {@code limit}. */
    public List<Notification> inbox(UUID recipientId, int limit) {
        throw new UnsupportedOperationException("T094: inbox read");
    }

    public long unreadCount(UUID recipientId) {
        throw new UnsupportedOperationException("T094: unread count");
    }

    /**
     * Marks the recipient's own notification read; the first read time is kept. Returns false, and
     * changes nothing, for a notification that does not belong to {@code recipientId}.
     */
    public boolean markRead(UUID recipientId, long notificationId, Instant at) {
        throw new UnsupportedOperationException("T094: read state");
    }
}
