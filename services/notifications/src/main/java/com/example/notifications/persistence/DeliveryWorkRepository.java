package com.example.notifications.persistence;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Leasing of durable delivery work (T093). Claims use {@code for update skip locked}, a fresh
 * unpredictable claim token per lease and one more attempt; pending work that is available and
 * leased work whose lease has expired are both claimable.
 */
public class DeliveryWorkRepository {

    private final JdbcTemplate jdbc;

    public DeliveryWorkRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<DeliveryWork> claim(Instant now, Duration lease, int limit) {
        throw new UnsupportedOperationException("T093: delivery work claim");
    }

    /** Marks leased work sent; false (and no change) without the current, unexpired claim token. */
    public boolean markSent(long workId, String claimToken, Instant now) {
        throw new UnsupportedOperationException("T093: delivery work completion");
    }

    public List<DeliveryWork> forNotification(long notificationId) {
        throw new UnsupportedOperationException("T093: delivery work read");
    }
}
