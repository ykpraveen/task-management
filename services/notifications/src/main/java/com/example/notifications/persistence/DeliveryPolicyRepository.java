package com.example.notifications.persistence;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Operator changes to the global email policy (T100; contracts/delivery.md "Email").
 *
 * <p>A change advances the epoch, closes the current history interval at {@code now} and opens
 * the next one, recording the operator and time, all in one transaction under a row lock.
 * Disabling also suppresses every pending email: nothing sendable is left behind. Work already
 * leased is suppressed by the delivery-time epoch recheck instead. Re-enabling never revives
 * old work: only events that occur inside the new enabled epoch get email work. Asking for the
 * state the policy already has changes nothing.
 */
public class DeliveryPolicyRepository {

    public static final String EMAIL = "email";

    /** The policy after the call; {@code changed} is false when it already had the requested state. */
    public record PolicyState(String channel, boolean enabled, long epoch, Instant updatedAt, String updatedBy,
            boolean changed, int suppressedPending) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public DeliveryPolicyRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public Optional<PolicyState> current(String channel) {
        return read(channel, false).map(row -> row.state(false, 0));
    }

    public Optional<PolicyState> change(String channel, boolean enabled, String actor, Instant now) {
        return transactions.execute(status -> {
            Optional<Row> locked = read(channel, true);
            if (locked.isEmpty()) {
                return Optional.<PolicyState>empty();
            }
            Row row = locked.get();
            if (row.enabled() == enabled) {
                return Optional.of(row.state(false, 0));
            }
            long next = row.epoch() + 1;
            Timestamp at = Timestamp.from(now);
            jdbc.update("""
                    update notification.delivery_policy_history set valid_to = greatest(valid_from, ?)
                    where channel = ? and valid_to is null
                    """, at, channel);
            jdbc.update("""
                    insert into notification.delivery_policy_history (channel, epoch, enabled, valid_from, changed_by)
                    values (?, ?, ?, ?, ?)
                    """, channel, next, enabled, at, actor);
            jdbc.update("""
                    update notification.delivery_policy set enabled = ?, epoch = ?, updated_at = ?, updated_by = ?
                    where channel = ?
                    """, enabled, next, at, actor, channel);
            int suppressed = enabled ? 0 : jdbc.update("""
                    update notification.delivery_work set state = 'suppressed', last_error = 'policy_disabled',
                        lease_until = null, claim_token = null
                    where channel = ? and state = 'pending'
                    """, channel);
            return Optional.of(new PolicyState(channel, enabled, next, now, actor, true, suppressed));
        });
    }

    private record Row(String channel, boolean enabled, long epoch, Instant updatedAt, String updatedBy) {
        PolicyState state(boolean changed, int suppressed) {
            return new PolicyState(channel, enabled, epoch, updatedAt, updatedBy, changed, suppressed);
        }
    }

    private Optional<Row> read(String channel, boolean lock) {
        List<Row> rows = jdbc.query(
                "select channel, enabled, epoch, updated_at, updated_by from notification.delivery_policy where channel = ?"
                        + (lock ? " for update" : ""),
                (rs, i) -> new Row(rs.getString("channel"), rs.getBoolean("enabled"), rs.getLong("epoch"),
                        rs.getTimestamp("updated_at").toInstant(), rs.getString("updated_by")),
                channel);
        return rows.stream().findFirst();
    }
}
