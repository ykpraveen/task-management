package com.example.notifications.delivery;

import java.sql.Timestamp;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Reads the {@code email} row of {@code notification.delivery_policy} and its history. Missing
 * rows mean email is disabled: there is never a sendable default.
 */
public class JdbcEmailPolicyStore implements EmailPolicyStore {

    private final JdbcTemplate jdbc;

    public JdbcEmailPolicyStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public EmailPolicy current() {
        List<EmailPolicy> rows = jdbc.query(
                "select enabled, epoch from notification.delivery_policy where channel = 'email'",
                (rs, i) -> new EmailPolicy(rs.getBoolean("enabled"), rs.getLong("epoch")));
        return rows.isEmpty() ? new EmailPolicy(false, 0) : rows.getFirst();
    }

    @Override
    public EmailPolicyHistory history() {
        return new EmailPolicyHistory(jdbc.query("""
                select epoch, enabled, valid_from, valid_to from notification.delivery_policy_history
                where channel = 'email' order by epoch
                """, (rs, i) -> {
                    Timestamp until = rs.getTimestamp("valid_to");
                    return new EmailPolicyHistory.Interval(rs.getLong("epoch"), rs.getBoolean("enabled"),
                            rs.getTimestamp("valid_from").toInstant(), until == null ? null : until.toInstant());
                }));
    }
}
