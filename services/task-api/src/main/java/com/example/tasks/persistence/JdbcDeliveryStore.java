package com.example.tasks.persistence;

import static com.example.tasks.persistence.JdbcTaskRepository.instant;
import static com.example.tasks.persistence.JdbcTaskRepository.single;
import static com.example.tasks.persistence.JdbcTaskRepository.timestamp;

import com.example.tasks.delivery.DeliveryStore;
import com.example.tasks.delivery.OutboxRecord;
import com.example.tasks.delivery.OutboxState;
import com.example.tasks.delivery.RecipientOutcome;
import com.example.tasks.delivery.Reminder;
import com.example.tasks.delivery.ReminderIdentity;
import com.example.tasks.delivery.ReminderScheduler;
import com.example.tasks.delivery.ReminderType;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.dao.IncorrectUpdateSemanticsDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@link DeliveryStore} over {@code task.task_outbox} and {@code task.reminder_identity} (V2, V4).
 * Every method runs in the caller's transaction; claims lock with {@code for update skip locked}
 * so concurrent workers never lease the same row.
 */
@Repository
public class JdbcDeliveryStore implements DeliveryStore {

    private static final String COLUMNS = """
            event_id, task_id, event_type, schema_version, actor_id, recipient_ids, reminder_type, reminder_due_at,
            created_at, available_at, state, claim_token, lease_until, attempt_count, last_error, outcomes::text as outcomes
            """;

    /** Outcomes are written by {@link #outcomesJson} only: UUID keys and two fixed values. */
    private static final Pattern OUTCOME = Pattern.compile("\"([0-9a-fA-F-]{36})\"\\s*:\\s*\"(delivered|suppressed)\"");

    private final JdbcTemplate jdbc;

    public JdbcDeliveryStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public OutboxRecord insert(OutboxRecord record) {
        if (record.eventId() != null) {
            throw new IllegalArgumentException("a new outbox event has no ID");
        }
        Long id = jdbc.query(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    insert into task.task_outbox (task_id, event_type, schema_version, actor_id, recipient_ids,
                        reminder_type, reminder_due_at, created_at, available_at, state, attempt_count)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    returning event_id
                    """);
            ps.setLong(1, record.taskId());
            ps.setString(2, record.eventType());
            ps.setInt(3, record.schemaVersion());
            ps.setObject(4, record.actorId(), Types.OTHER);
            ps.setArray(5, connection.createArrayOf("uuid", record.recipientIds().toArray()));
            ps.setString(6, record.reminder() == null ? null : record.reminder().type().wireValue());
            ps.setObject(7, record.reminder() == null ? null : timestamp(record.reminder().dueAt()));
            ps.setObject(8, timestamp(record.createdAt()));
            ps.setObject(9, timestamp(record.availableAt()));
            ps.setString(10, wire(record.state()));
            ps.setInt(11, record.attemptCount());
            return ps;
        }, rs -> rs.next() ? rs.getLong(1) : null);
        return record.withEventId(id);
    }

    @Override
    public Optional<OutboxRecord> findForUpdate(long eventId) {
        return single(jdbc.query("select " + COLUMNS + " from task.task_outbox where event_id = ? for update",
                JdbcDeliveryStore::map, eventId));
    }

    @Override
    public List<OutboxRecord> lockClaimable(Instant now, int limit) {
        return jdbc.query("select " + COLUMNS + """
                 from task.task_outbox
                where (state = 'pending' and available_at <= ?) or (state = 'leased' and lease_until <= ?)
                order by available_at, event_id
                limit ?
                for update skip locked
                """, JdbcDeliveryStore::map, timestamp(now), timestamp(now), limit);
    }

    @Override
    public void update(OutboxRecord record) {
        int updated = jdbc.update("""
                update task.task_outbox
                   set available_at = ?, state = ?, claim_token = ?, lease_until = ?, attempt_count = ?, last_error = ?,
                       outcomes = ?::jsonb,
                       acknowledged_at = case when ? = 'acknowledged' then coalesce(acknowledged_at, now()) else null end
                 where event_id = ?
                """, timestamp(record.availableAt()), wire(record.state()), record.claimToken(),
                timestamp(record.leaseUntil()), record.attemptCount(), record.lastError(), outcomesJson(record.outcomes()),
                wire(record.state()), record.eventId());
        if (updated != 1) {
            throw new IncorrectUpdateSemanticsDataAccessException("no outbox event " + record.eventId());
        }
    }

    @Override
    public Optional<ReminderIdentity> findReminder(long taskId, UUID recipientId, ReminderType type, Instant dueAt) {
        return single(jdbc.query("""
                select task_id, recipient_id, reminder_type, due_at, event_id, processed_at, outcome
                  from task.reminder_identity
                 where task_id = ? and recipient_id = ? and reminder_type = ? and due_at = ?
                """, JdbcDeliveryStore::mapReminder, taskId, recipientId, type.wireValue(), timestamp(dueAt)));
    }

    @Override
    public void saveReminder(ReminderIdentity identity) {
        jdbc.update("""
                insert into task.reminder_identity (task_id, recipient_id, reminder_type, due_at, event_id, processed_at, outcome)
                values (?, ?, ?, ?, ?, ?, ?)
                on conflict (task_id, recipient_id, reminder_type, due_at) do update
                   set event_id = excluded.event_id, processed_at = excluded.processed_at, outcome = excluded.outcome
                """, identity.taskId(), identity.recipientId(), identity.type().wireValue(), timestamp(identity.dueAt()),
                identity.eventId(), timestamp(identity.processedAt()),
                identity.outcome() == null ? null : identity.outcome().name().toLowerCase(Locale.ROOT));
    }

    /**
     * Open tasks with a deadline at or before {@code horizon}, earliest first, leaving out tasks for
     * which every reminder applicable now already has an identity that was not suppressed, so that
     * long-overdue open tasks cannot crowd new reminders out of the bounded batch. "Now" is the
     * horizon less {@link ReminderScheduler#DUE_SOON_LEAD}, as the scheduler computes it.
     */
    @Override
    public List<Long> reminderCandidates(Instant horizon, int limit) {
        Instant now = horizon.minus(ReminderScheduler.DUE_SOON_LEAD);
        return jdbc.queryForList("""
                select t.id
                  from task.task t
                 where t.status in ('todo', 'in_progress', 'blocked')
                   and t.due_at is not null
                   and t.due_at <= ?
                   and not (
                       case when t.due_at > ? then
                           exists (select 1 from task.reminder_identity r
                                    where r.task_id = t.id and r.recipient_id = t.assignee_id
                                      and r.reminder_type = 'due_soon' and r.due_at = t.due_at
                                      and r.outcome is distinct from 'suppressed')
                       else
                           exists (select 1 from task.reminder_identity r
                                    where r.task_id = t.id and r.recipient_id = t.creator_id
                                      and r.reminder_type = 'overdue' and r.due_at = t.due_at
                                      and r.outcome is distinct from 'suppressed')
                           and exists (select 1 from task.reminder_identity r
                                    where r.task_id = t.id and r.recipient_id = t.assignee_id
                                      and r.reminder_type = 'overdue' and r.due_at = t.due_at
                                      and r.outcome is distinct from 'suppressed')
                       end)
                 order by t.due_at, t.id
                 limit ?
                """, Long.class, timestamp(horizon), timestamp(now), limit);
    }

    // ------------------------------------------------------------------ mapping

    private static OutboxRecord map(ResultSet rs, int row) throws SQLException {
        Array recipients = rs.getArray("recipient_ids");
        List<UUID> recipientIds = recipients == null ? List.of() : Arrays.stream((Object[]) recipients.getArray())
                .map(value -> value instanceof UUID uuid ? uuid : UUID.fromString(value.toString())).toList();
        String reminderType = rs.getString("reminder_type");
        Reminder reminder = reminderType == null ? null
                : new Reminder(reminderType(reminderType), instant(rs, "reminder_due_at"));
        return new OutboxRecord(
                rs.getLong("event_id"),
                rs.getLong("task_id"),
                rs.getString("event_type"),
                rs.getInt("schema_version"),
                rs.getObject("actor_id", UUID.class),
                recipientIds,
                reminder,
                instant(rs, "created_at"),
                instant(rs, "available_at"),
                OutboxState.valueOf(rs.getString("state").toUpperCase(Locale.ROOT)),
                rs.getString("claim_token"),
                instant(rs, "lease_until"),
                rs.getInt("attempt_count"),
                rs.getString("last_error"),
                parseOutcomes(rs.getString("outcomes")));
    }

    private static ReminderIdentity mapReminder(ResultSet rs, int row) throws SQLException {
        String outcome = rs.getString("outcome");
        return new ReminderIdentity(
                rs.getLong("task_id"),
                rs.getObject("recipient_id", UUID.class),
                reminderType(rs.getString("reminder_type")),
                instant(rs, "due_at"),
                rs.getLong("event_id"),
                instant(rs, "processed_at"),
                outcome == null ? null : RecipientOutcome.valueOf(outcome.toUpperCase(Locale.ROOT)));
    }

    private static ReminderType reminderType(String wire) {
        for (ReminderType type : ReminderType.values()) {
            if (type.wireValue().equals(wire)) {
                return type;
            }
        }
        throw new IllegalStateException("unknown reminder type in task.task_outbox");
    }

    private static String wire(OutboxState state) {
        return state.name().toLowerCase(Locale.ROOT);
    }

    static String outcomesJson(Map<UUID, RecipientOutcome> outcomes) {
        return outcomes.entrySet().stream()
                .map(e -> "\"" + e.getKey() + "\":\"" + e.getValue().name().toLowerCase(Locale.ROOT) + "\"")
                .collect(Collectors.joining(",", "{", "}"));
    }

    static Map<UUID, RecipientOutcome> parseOutcomes(String json) {
        Map<UUID, RecipientOutcome> outcomes = new LinkedHashMap<>();
        if (json == null) {
            return outcomes;
        }
        Matcher matcher = OUTCOME.matcher(json);
        while (matcher.find()) {
            outcomes.put(UUID.fromString(matcher.group(1)), RecipientOutcome.valueOf(matcher.group(2).toUpperCase(Locale.ROOT)));
        }
        return outcomes;
    }
}
