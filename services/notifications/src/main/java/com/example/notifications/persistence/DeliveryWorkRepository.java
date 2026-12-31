package com.example.notifications.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Leasing of durable delivery work (T093). Claims use {@code for update skip locked}, a fresh
 * unpredictable claim token per lease and one more attempt; pending work that is available and
 * leased work whose lease has expired are both claimable. Every completion is fenced by the
 * current, unexpired claim token.
 */
public class DeliveryWorkRepository {

    public static final Set<String> ALL_CHANNELS = Set.of("realtime_hint", "email");
    public static final int MAX_ATTEMPTS = 10;

    private static final Pattern CODE = Pattern.compile("[a-z][a-z_]{0,63}");
    private static final String COLUMNS = """
            id, notification_id, channel, state, event_idempotency_key, claim_token, lease_until, attempt_count, policy_epoch
            """;

    private final JdbcTemplate jdbc;

    public DeliveryWorkRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<DeliveryWork> claim(Instant now, Duration lease, int limit) {
        return claim(now, lease, limit, ALL_CHANNELS);
    }

    /**
     * Leases up to {@code limit} claimable rows of the given channels, oldest first. Work that
     * already used {@value #MAX_ATTEMPTS} attempts and whose lease expired is retained as failed
     * instead of being leased again.
     */
    public List<DeliveryWork> claim(Instant now, Duration lease, int limit, Collection<String> channels) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be 1..100");
        }
        if (channels.isEmpty()) {
            return List.of();
        }
        String[] channelArray = channels.toArray(String[]::new);
        Timestamp at = Timestamp.from(now);
        jdbc.update("""
                update notification.delivery_work
                set state = 'failed', claim_token = null, lease_until = null,
                    last_error = coalesce(last_error, 'lease_expired')
                where state = 'leased' and lease_until <= ? and attempt_count >= ? and channel = any (?)
                """, at, MAX_ATTEMPTS, channelArray);
        // gen_random_uuid() is volatile and cryptographically random: each row gets its own token.
        return jdbc.query("""
                with next as (
                    select id from notification.delivery_work
                    where channel = any (?) and attempt_count < ?
                      and ((state = 'pending' and available_at <= ?) or (state = 'leased' and lease_until <= ?))
                    order by available_at, id
                    limit ?
                    for update skip locked
                )
                update notification.delivery_work w
                set state = 'leased',
                    claim_token = replace(gen_random_uuid()::text, '-', '') || replace(gen_random_uuid()::text, '-', ''),
                    lease_until = ?, attempt_count = w.attempt_count + 1
                from next where w.id = next.id
                returning w.id, w.notification_id, w.channel, w.state, w.event_idempotency_key, w.claim_token,
                          w.lease_until, w.attempt_count, w.policy_epoch
                """, DeliveryWorkRepository::map,
                channelArray, MAX_ATTEMPTS, at, at, limit, Timestamp.from(now.plus(lease)));
    }

    /** Marks leased work sent; false (and no change) without the current, unexpired claim token. */
    public boolean markSent(long workId, String claimToken, Instant now) {
        return complete(workId, claimToken, now, new DeliveryOutcome.Sent(null));
    }

    /** Persists one attempt's outcome; false (and no change) without the current, unexpired claim token. */
    public boolean complete(long workId, String claimToken, Instant now, DeliveryOutcome outcome) {
        Timestamp at = Timestamp.from(now);
        return switch (outcome) {
            case DeliveryOutcome.Sent sent -> fenced("""
                    state = 'sent', sent_at = ?, provider_receipt = ?, last_error = null
                    """, workId, claimToken, at, at, truncate(sent.providerReceipt()));
            case DeliveryOutcome.Retry retry -> fenced("""
                    state = 'pending', available_at = ?, last_error = ?
                    """, workId, claimToken, at, Timestamp.from(retry.availableAt()), code(retry.code()));
            case DeliveryOutcome.Failed failed -> fenced("state = 'failed', last_error = ?",
                    workId, claimToken, at, code(failed.code()));
            case DeliveryOutcome.Unknown unknown -> fenced("state = 'unknown', last_error = ?",
                    workId, claimToken, at, code(unknown.code()));
            case DeliveryOutcome.Suppressed suppressed -> fenced("state = 'suppressed', last_error = ?",
                    workId, claimToken, at, code(suppressed.reason()));
        };
    }

    private boolean fenced(String assignments, long workId, String claimToken, Timestamp now, Object... values) {
        Object[] args = new Object[values.length + 3];
        System.arraycopy(values, 0, args, 0, values.length);
        args[values.length] = workId;
        args[values.length + 1] = claimToken;
        args[values.length + 2] = now;
        return jdbc.update("update notification.delivery_work set " + assignments.strip()
                + ", claim_token = null, lease_until = null"
                + " where id = ? and state = 'leased' and claim_token = ? and lease_until > ?", args) == 1;
    }

    public List<DeliveryWork> forNotification(long notificationId) {
        return jdbc.query("select " + COLUMNS + " from notification.delivery_work where notification_id = ? order by id",
                DeliveryWorkRepository::map, notificationId);
    }

    public Optional<DeliveryWork> find(long workId) {
        return jdbc.query("select " + COLUMNS + " from notification.delivery_work where id = ?",
                DeliveryWorkRepository::map, workId).stream().findFirst();
    }

    // ------------------------------------------------------------------ operator replay

    /** Why a replay was refused; {@code null} from {@link #replay} means it was requeued. */
    public enum ReplayRefusal {
        NOT_FOUND,
        /** Only failed work, or unknown Realtime hints (duplicates are harmless), may be replayed. */
        NOT_REPLAYABLE,
        /** An email whose earlier submission is unknown could be sent twice: investigate instead. */
        AMBIGUOUS_EMAIL
    }

    /**
     * Explicit safe replay: requeues {@code failed} work (any channel) and {@code unknown} Realtime
     * hints with a fresh attempt budget, recording the operator and time. Unknown email is refused.
     */
    public Optional<ReplayRefusal> replay(long workId, String actor, Instant now) {
        Optional<DeliveryWork> found = find(workId);
        if (found.isEmpty()) {
            return Optional.of(ReplayRefusal.NOT_FOUND);
        }
        DeliveryWork work = found.get();
        if ("unknown".equals(work.state()) && "email".equals(work.channel())) {
            return Optional.of(ReplayRefusal.AMBIGUOUS_EMAIL);
        }
        boolean replayable = "failed".equals(work.state())
                || ("unknown".equals(work.state()) && "realtime_hint".equals(work.channel()));
        if (!replayable) {
            return Optional.of(ReplayRefusal.NOT_REPLAYABLE);
        }
        Timestamp at = Timestamp.from(now);
        int changed = jdbc.update("""
                with requeued as (
                    update notification.delivery_work
                    set state = 'pending', available_at = ?, attempt_count = 0, claim_token = null, lease_until = null
                    where id = ? and state = ?
                    returning id, last_error
                )
                insert into notification.delivery_replay (work_id, previous_state, previous_error, replayed_by, replayed_at)
                select id, ?, last_error, ?, ? from requeued
                """, at, workId, work.state(), work.state(), actor, at);
        return changed == 1 ? Optional.empty() : Optional.of(ReplayRefusal.NOT_REPLAYABLE);
    }

    // ------------------------------------------------------------------ helpers

    private static String code(String code) {
        return code != null && CODE.matcher(code).matches() ? code : "unclassified";
    }

    private static String truncate(String receipt) {
        return receipt == null || receipt.length() <= 200 ? receipt : receipt.substring(0, 200);
    }

    private static DeliveryWork map(ResultSet rs, int row) throws SQLException {
        Timestamp lease = rs.getTimestamp("lease_until");
        return new DeliveryWork(rs.getLong("id"), rs.getLong("notification_id"), rs.getString("channel"),
                rs.getString("state"), rs.getString("event_idempotency_key"), rs.getString("claim_token"),
                lease == null ? null : lease.toInstant(), rs.getInt("attempt_count"), rs.getLong("policy_epoch"));
    }
}
