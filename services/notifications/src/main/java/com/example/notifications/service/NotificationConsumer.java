package com.example.notifications.service;

import com.example.notifications.security.ActiveUserDirectory;
import java.time.Clock;
import java.util.Collection;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Transactional event consumption (T092; contracts/delivery.md "Consumer transaction",
 * data-model.md "Notification-owned schema"). Becomes a Spring bean in T092.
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

    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager transactions;
    private final ActiveUserDirectory directory;
    private final Clock clock;

    public NotificationConsumer(JdbcTemplate jdbc, PlatformTransactionManager transactions,
            ActiveUserDirectory directory, Clock clock) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.directory = directory;
        this.clock = clock;
    }

    public ConsumeResult consume(TaskEvent event, Collection<UUID> applicableRecipients) {
        throw new UnsupportedOperationException("T092: event consumption");
    }
}
