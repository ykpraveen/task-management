package com.example.notifications.service;

import com.example.notifications.delivery.EmailTemplate;
import com.example.notifications.delivery.JdbcEmailPolicyStore;
import com.example.notifications.security.ActiveUserDirectory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Transactional event consumption (T092; contracts/delivery.md "Consumer transaction",
 * data-model.md "Notification-owned schema").
 *
 * <p>Rules the implementation must meet (tested by NotificationConsumerPostgresTest):
 * <ul>
 *   <li>Validates the envelope: schema version 1, a lowercase event type, a positive event ID, at most
 *       16 recipients; otherwise {@link EventRejectedException.Reason#INVALID_ENVELOPE} and nothing is
 *       written.</li>
 *   <li>In one transaction: records the event ID with a SHA-256 hash of the canonical envelope, one
 *       inbox notification per delivered recipient, its {@code realtime_hint} delivery work (plus
 *       {@code email} work only when the email policy was enabled at {@code occurredAt}), and the
 *       outcome for every original recipient.</li>
 *   <li>A recipient is DELIVERED only if the task API resolved it as applicable
 *       ({@code applicableRecipients}), it is one of the event's candidates, it is not the actor and the
 *       identity directory says it is active; otherwise SUPPRESSED. Recipients are never added.</li>
 *   <li>A repeated event ID with the same hash returns the stored outcomes ({@code replayed}) and
 *       writes nothing, whatever {@code applicableRecipients} says now. The same ID with another hash
 *       is {@link EventRejectedException.Reason#PAYLOAD_CONFLICT} and changes nothing.</li>
 *   <li>If the directory is unavailable, nothing is written and the call fails, so the event is retried.</li>
 * </ul>
 */
public class NotificationConsumer {

    public static final int MAX_RECIPIENTS = 16;
    public static final String CHANNEL_REALTIME = "realtime_hint";
    public static final String CHANNEL_EMAIL = "email";

    private static final Pattern EVENT_TYPE = Pattern.compile("[a-z][a-z_]{0,63}");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ActiveUserDirectory directory;
    private final JdbcEmailPolicyStore policy;
    private final Clock clock;

    public NotificationConsumer(JdbcTemplate jdbc, PlatformTransactionManager transactions,
            ActiveUserDirectory directory, Clock clock) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactions);
        this.directory = directory;
        this.policy = new JdbcEmailPolicyStore(jdbc);
        this.clock = clock;
    }

    public ConsumeResult consume(TaskEvent event, Collection<UUID> applicableRecipients) {
        List<UUID> candidates = validate(event);
        String hash = hash(event, candidates);

        // Cheap replay path first: a redelivery must not depend on the directory or the task API.
        Optional<ConsumeResult> stored = stored(event.eventId(), hash);
        if (stored.isPresent()) {
            return stored.get();
        }

        Map<UUID, RecipientOutcome> outcomes = decide(event, candidates, Set.copyOf(applicableRecipients));
        return transactions.execute(status -> write(event, hash, outcomes));
    }

    // ------------------------------------------------------------------ validation and hashing

    private static List<UUID> validate(TaskEvent event) {
        if (event == null) {
            throw invalid("missing envelope");
        }
        if (event.schemaVersion() != TaskEvent.SCHEMA_VERSION) {
            throw invalid("unsupported schema version");
        }
        if (event.eventId() <= 0 || event.taskId() <= 0) {
            throw invalid("IDs must be positive");
        }
        if (event.eventType() == null || !EVENT_TYPE.matcher(event.eventType()).matches()
                || !NotificationTypes.isKnownEventType(event.eventType())) {
            throw invalid("unknown event type");
        }
        if (event.occurredAt() == null) {
            throw invalid("missing occurrence time");
        }
        if (event.recipientIds() == null || event.recipientIds().size() > MAX_RECIPIENTS
                || event.recipientIds().stream().anyMatch(java.util.Objects::isNull)) {
            throw invalid("recipient candidates missing or out of bounds");
        }
        boolean reminderEvent = NotificationTypes.REMINDER_TYPES.contains(event.eventType());
        if (event.reminder() != null && !event.reminder().type().equals(event.eventType())) {
            throw invalid("reminder type does not match the event type");
        }
        if (reminderEvent != (event.reminder() != null)) {
            throw invalid("reminder presence does not match the event type");
        }
        return List.copyOf(new LinkedHashSet<>(event.recipientIds()));
    }

    private static EventRejectedException invalid(String message) {
        return new EventRejectedException(EventRejectedException.Reason.INVALID_ENVELOPE, message);
    }

    /** SHA-256 over a canonical rendering: recipient order and duplicates do not matter. */
    static String hash(TaskEvent event, List<UUID> candidates) {
        String recipients = candidates.stream().map(UUID::toString).sorted().collect(Collectors.joining(","));
        String canonical = String.join("|",
                "v" + event.schemaVersion(),
                Long.toString(event.eventId()),
                event.eventType(),
                Long.toString(event.taskId()),
                event.actorId() == null ? "-" : event.actorId().toString(),
                event.occurredAt().toString(),
                recipients,
                event.reminder() == null ? "-" : event.reminder().type() + "@" + event.reminder().dueAt());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ------------------------------------------------------------------ recipients

    private Map<UUID, RecipientOutcome> decide(TaskEvent event, List<UUID> candidates, Set<UUID> applicable) {
        Map<UUID, RecipientOutcome> outcomes = new LinkedHashMap<>();
        for (UUID candidate : candidates) {
            boolean deliver = applicable.contains(candidate) && !candidate.equals(event.actorId());
            if (deliver) {
                switch (directory.status(candidate)) {
                    case ACTIVE -> {
                    }
                    case INACTIVE -> deliver = false;
                    case UNAVAILABLE -> throw new DataAccessResourceFailureException("identity directory unavailable");
                }
            }
            outcomes.put(candidate, deliver ? RecipientOutcome.DELIVERED : RecipientOutcome.SUPPRESSED);
        }
        return outcomes;
    }

    // ------------------------------------------------------------------ persistence

    private ConsumeResult write(TaskEvent event, String hash, Map<UUID, RecipientOutcome> outcomes) {
        int inserted = jdbc.update("""
                insert into notification.consumed_event (event_id, payload_hash, outcomes)
                values (?, ?, ?::jsonb)
                on conflict (event_id) do nothing
                """, event.eventId(), hash, outcomesJson(outcomes));
        if (inserted == 0) {
            // A concurrent redelivery committed first; this transaction has written nothing.
            return stored(event.eventId(), hash).orElseThrow(
                    () -> new IllegalStateException("consumed event vanished: " + event.eventId()));
        }

        Instant now = clock.instant();
        OptionalLong emailEpoch = emailEligible(event.eventType())
                ? policy.history().enabledEpochAt(event.occurredAt())
                : OptionalLong.empty();
        for (Map.Entry<UUID, RecipientOutcome> entry : outcomes.entrySet()) {
            if (entry.getValue() != RecipientOutcome.DELIVERED) {
                continue;
            }
            UUID recipient = entry.getKey();
            Long notificationId = jdbc.queryForObject("""
                    insert into notification.notification (source_event_id, recipient_id, task_id, type, created_at)
                    values (?, ?, ?, ?, ?)
                    returning id
                    """, Long.class, event.eventId(), recipient, event.taskId(), event.eventType(), Timestamp.from(now));
            insertWork(notificationId, CHANNEL_REALTIME, event.eventId(), recipient, 0, now);
            if (emailEpoch.isPresent()) {
                insertWork(notificationId, CHANNEL_EMAIL, event.eventId(), recipient, emailEpoch.getAsLong(), now);
            }
        }
        return new ConsumeResult(event.eventId(), outcomes, false);
    }

    private void insertWork(long notificationId, String channel, long eventId, UUID recipient, long epoch, Instant now) {
        jdbc.update("""
                insert into notification.delivery_work
                    (notification_id, channel, event_idempotency_key, state, available_at, policy_epoch, created_at)
                values (?, ?, ?, 'pending', ?, ?, ?)
                """, notificationId, channel, channel + ":" + eventId + ":" + recipient, Timestamp.from(now), epoch,
                Timestamp.from(now));
    }

    private static boolean emailEligible(String eventType) {
        return NotificationTypes.publicType(eventType)
                .map(type -> java.util.Arrays.stream(EmailTemplate.values()).anyMatch(t -> t.notificationType().equals(type)))
                .orElse(false);
    }

    private Optional<ConsumeResult> stored(long eventId, String hash) {
        List<String> hashes = jdbc.queryForList(
                "select payload_hash from notification.consumed_event where event_id = ?", String.class, eventId);
        if (hashes.isEmpty()) {
            return Optional.empty();
        }
        if (!hashes.getFirst().equals(hash)) {
            throw new EventRejectedException(EventRejectedException.Reason.PAYLOAD_CONFLICT,
                    "event " + eventId + " was consumed before with a different payload");
        }
        Map<UUID, RecipientOutcome> outcomes = new LinkedHashMap<>();
        jdbc.query("""
                select o.key, o.value from notification.consumed_event e, jsonb_each_text(e.outcomes) o
                where e.event_id = ?
                """, rs -> {
                    outcomes.put(UUID.fromString(rs.getString("key")),
                            RecipientOutcome.valueOf(rs.getString("value").toUpperCase(java.util.Locale.ROOT)));
                }, eventId);
        return Optional.of(new ConsumeResult(eventId, outcomes, true));
    }

    private static String outcomesJson(Map<UUID, RecipientOutcome> outcomes) {
        // Keys are UUIDs and values a closed enum: nothing here needs escaping.
        return outcomes.entrySet().stream()
                .map(e -> "\"" + e.getKey() + "\":\"" + e.getValue().name().toLowerCase(java.util.Locale.ROOT) + "\"")
                .collect(Collectors.joining(",", "{", "}"));
    }
}
