package com.example.tasks.delivery;

import com.example.tasks.directory.DirectoryRepository;
import com.example.tasks.directory.DirectoryRepository.DirectoryEntry;
import com.example.tasks.domain.Task;
import com.example.tasks.operations.ApiException;
import com.example.tasks.operations.ProblemCode;
import com.example.tasks.persistence.TaskRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Task-owned side of the delivery contract (contracts/delivery.md, contracts/http-api.md
 * "Internal task API"): claim, acknowledge, retry and resolve outbox events for the notification
 * worker, and the envelopes task mutations write in their own transaction (T089/T090).
 *
 * <p>Envelopes ({@link #announce}) carry IDs, the event type, the actor and recipient candidates
 * only: never titles, descriptions, comments, filenames or reasons. The actor is never a
 * recipient, recipients are de-duplicated, and an event with no recipient is not written.
 *
 * <p>Rules the implementation must meet (tested by OutboxReminderServiceTest):
 * <ul>
 *   <li>{@code claim}: batch 1..{@value #MAX_BATCH} (otherwise VALIDATION_FAILED); each claimed event
 *       gets a fresh unpredictable claim token, a lease of {@link #LEASE} and one more attempt. An
 *       abandoned lease that already used {@value #MAX_ATTEMPTS} attempts becomes FAILED with
 *       {@code lease_expired} instead of being claimed again.</li>
 *   <li>{@code acknowledge}, {@code retry} and {@code resolve} need the current claim token and an
 *       unexpired lease; otherwise STALE_VERSION (409). An unknown event is NOT_FOUND. Repeating an
 *       acknowledgment with the same token is a no-op.</li>
 *   <li>{@code acknowledge} records one outcome per original recipient (others are
 *       VALIDATION_FAILED) and marks reminder identities processed with that outcome.</li>
 *   <li>{@code retry} takes a sanitized failure code ({@code [a-z][a-z_]{0,63}}); the event becomes
 *       pending again after {@code min(2^(attempts-1) s, 60 s)}, or FAILED once it has used
 *       {@value #MAX_ATTEMPTS} attempts.</li>
 *   <li>{@code resolve} returns the original recipients that are still applicable: current
 *       participants that are active, and for reminders only while the task is open, the deadline
 *       is still the reminder's, a due-soon deadline has not passed and its recipient is still the
 *       assignee. Recipients are never added.</li>
 * </ul>
 */
@Service
@Transactional
public class TaskOutboxService {

    public static final int MAX_BATCH = 100;
    public static final int SCHEMA_VERSION = 1;
    public static final Duration LEASE = Duration.ofSeconds(60);
    public static final int MAX_ATTEMPTS = 10;
    public static final Duration MAX_BACKOFF = Duration.ofSeconds(60);

    /** Envelope event types written by task mutations (activity names where one exists). */
    public static final String TASK_ASSIGNED = "task_assigned";
    public static final String TASK_REASSIGNED = "task_reassigned";
    public static final String DEADLINE_CHANGED = "deadline_changed";
    public static final String DEADLINE_REMOVED = "deadline_removed";
    public static final String STATUS_CHANGED = "status_changed";
    public static final String TASK_BLOCKED = "task_blocked";
    public static final String TASK_COMPLETED = "task_completed";
    public static final String TASK_REOPENED = "task_reopened";
    public static final String TASK_CANCELLED = "task_cancelled";
    public static final String REQUEST_SUBMITTED = "deadline_request_submitted";
    public static final String REQUEST_APPROVED = "deadline_request_approved";
    public static final String REQUEST_DECLINED = "deadline_request_declined";
    public static final String REQUEST_WITHDRAWN = "deadline_request_withdrawn";
    public static final String REQUEST_SUPERSEDED = "deadline_request_superseded";

    private static final Pattern FAILURE_CODE = Pattern.compile("[a-z][a-z_]{0,63}");
    private static final Pattern WORKER_ID = Pattern.compile("[A-Za-z0-9._:-]{1,100}");
    private static final String LEASE_EXPIRED = "lease_expired";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder TOKENS = Base64.getUrlEncoder().withoutPadding();

    private final DeliveryStore store;
    private final TaskRepository tasks;
    private final DirectoryRepository directory;
    private final Clock clock;

    public TaskOutboxService(DeliveryStore store, TaskRepository tasks, DirectoryRepository directory, Clock clock) {
        this.store = store;
        this.tasks = tasks;
        this.directory = directory;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ envelopes (T089)

    /** Announces {@code eventType} on {@code task} to its participants other than the actor. */
    public Optional<OutboxRecord> announce(Task task, UUID actor, String eventType) {
        return announceTo(task, actor, eventType, List.of(task.creatorId(), task.assigneeId()));
    }

    /**
     * Writes a pending envelope addressed to {@code candidates} less the actor, in the caller's
     * transaction; nothing when no recipient remains. Access is rechecked at delivery.
     */
    public Optional<OutboxRecord> announceTo(Task task, UUID actor, String eventType, Collection<UUID> candidates) {
        Objects.requireNonNull(task.id(), "task must be stored");
        List<UUID> recipients = candidates.stream().filter(Objects::nonNull).filter(r -> !r.equals(actor))
                .distinct().toList();
        if (recipients.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(store.insert(OutboxRecord.pending(task.id(), eventType, SCHEMA_VERSION, actor,
                recipients, null, clock.instant())));
    }

    // ------------------------------------------------------------------ worker contract (T090)

    public List<ClaimedEvent> claim(String workerId, int batchSize) {
        if (batchSize < 1 || batchSize > MAX_BATCH) {
            throw ApiException.validation("batchSize", "OUT_OF_RANGE", "Claim between 1 and 100 events.");
        }
        if (workerId == null || !WORKER_ID.matcher(workerId).matches()) {
            throw ApiException.validation("workerId", "INVALID", "The worker ID is invalid.");
        }
        Instant now = clock.instant();
        List<ClaimedEvent> claimed = new ArrayList<>();
        // Rows that exhausted their attempts are failed instead of claimed, so look again for the rest.
        for (int round = 0; round < MAX_ATTEMPTS && claimed.size() < batchSize; round++) {
            List<OutboxRecord> rows = store.lockClaimable(now, batchSize - claimed.size());
            if (rows.isEmpty()) {
                break;
            }
            for (OutboxRecord row : rows) {
                if (row.attemptCount() >= MAX_ATTEMPTS) {
                    store.update(row.failed(row.state() == OutboxState.LEASED ? LEASE_EXPIRED
                            : Optional.ofNullable(row.lastError()).orElse(LEASE_EXPIRED)));
                    continue;
                }
                OutboxRecord leased = row.leased(newToken(), now.plus(LEASE));
                store.update(leased);
                claimed.add(new ClaimedEvent(leased.eventId(), leased.taskId(), leased.eventType(), leased.schemaVersion(),
                        leased.actorId(), leased.recipientIds(), leased.createdAt(), leased.reminder(),
                        leased.claimToken(), leased.leaseUntil()));
            }
        }
        return claimed;
    }

    public void acknowledge(long eventId, String claimToken, Map<UUID, RecipientOutcome> outcomes) {
        OutboxRecord row = store.findForUpdate(eventId).orElseThrow(ApiException::notFound);
        if (row.state() == OutboxState.ACKNOWLEDGED && tokenMatches(row, claimToken)) {
            return;
        }
        Instant now = clock.instant();
        requireCurrentLease(row, claimToken, now);
        if (outcomes == null || outcomes.values().stream().anyMatch(Objects::isNull)
                || !outcomes.keySet().equals(new HashSet<>(row.recipientIds()))) {
            throw ApiException.validation("outcomes", "RECIPIENTS_MISMATCH",
                    "Report one outcome for each original recipient.");
        }
        Map<UUID, RecipientOutcome> ordered = new LinkedHashMap<>();
        row.recipientIds().forEach(r -> ordered.put(r, outcomes.get(r)));
        store.update(row.acknowledged(ordered));

        Reminder reminder = row.reminder();
        if (reminder != null) {
            for (Map.Entry<UUID, RecipientOutcome> entry : ordered.entrySet()) {
                store.findReminder(row.taskId(), entry.getKey(), reminder.type(), reminder.dueAt())
                        .filter(identity -> identity.eventId() == eventId)
                        .ifPresent(identity -> store.saveReminder(new ReminderIdentity(identity.taskId(),
                                identity.recipientId(), identity.type(), identity.dueAt(), eventId, now, entry.getValue())));
            }
        }
    }

    public void retry(long eventId, String claimToken, String failureCode) {
        OutboxRecord row = store.findForUpdate(eventId).orElseThrow(ApiException::notFound);
        Instant now = clock.instant();
        requireCurrentLease(row, claimToken, now);
        if (failureCode == null || !FAILURE_CODE.matcher(failureCode).matches()) {
            throw ApiException.validation("failureCode", "INVALID", "Use a lowercase failure code.");
        }
        if (row.attemptCount() >= MAX_ATTEMPTS) {
            store.update(row.failed(failureCode));
            return;
        }
        store.update(row.retryAt(now.plus(backoff(row.attemptCount())), failureCode));
    }

    public ResolvedEvent resolve(long eventId, String claimToken) {
        OutboxRecord row = store.findForUpdate(eventId).orElseThrow(ApiException::notFound);
        Instant now = clock.instant();
        requireCurrentLease(row, claimToken, now);
        Optional<Task> task = tasks.find(row.taskId());
        List<UUID> recipients = new ArrayList<>();
        List<UUID> suppressed = new ArrayList<>();
        for (UUID recipient : new LinkedHashSet<>(row.recipientIds())) {
            boolean applicable = task.isPresent() && applicable(task.get(), recipient, row.reminder(), now)
                    && isActive(recipient);
            (applicable ? recipients : suppressed).add(recipient);
        }
        return new ResolvedEvent(eventId, row.eventType(), row.reminder(), recipients, suppressed);
    }

    /**
     * The task-owned authorization check for notification reads and sends (contracts/http-api.md
     * {@code POST /authorization/check}): allowed only for an active current participant of an
     * existing task. Answers allowed/denied only, never task content. At most {@value #MAX_BATCH}.
     */
    @Transactional(readOnly = true)
    public List<Boolean> checkAccess(List<AccessCheck> checks) {
        if (checks == null || checks.isEmpty() || checks.size() > MAX_BATCH) {
            throw ApiException.validation("checks", "OUT_OF_RANGE", "Check between 1 and 100 pairs.");
        }
        Map<Long, Optional<Task>> taskCache = new HashMap<>();
        Map<UUID, Boolean> activeCache = new HashMap<>();
        List<Boolean> allowed = new ArrayList<>(checks.size());
        for (AccessCheck check : checks) {
            Optional<Task> task = taskCache.computeIfAbsent(check.taskId(), tasks::find);
            boolean ok = task.isPresent() && task.get().isParticipant(check.userId())
                    && activeCache.computeIfAbsent(check.userId(), this::isActive);
            allowed.add(ok);
        }
        return allowed;
    }

    public record AccessCheck(long taskId, UUID userId) {

        public AccessCheck {
            Objects.requireNonNull(userId, "userId");
        }
    }

    /** {@code min(2^(attempts-1) s, 60 s)}. */
    static Duration backoff(int attempts) {
        int exponent = Math.max(0, Math.min(attempts - 1, 6));
        Duration delay = Duration.ofSeconds(1L << exponent);
        return delay.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : delay;
    }

    private static boolean applicable(Task task, UUID recipient, Reminder reminder, Instant now) {
        if (!task.isParticipant(recipient)) {
            return false;
        }
        if (reminder == null) {
            return true;
        }
        if (!task.status().isOpen() || task.deadline() == null || !task.deadline().dueAt().equals(reminder.dueAt())) {
            return false;
        }
        return switch (reminder.type()) {
            case DUE_SOON -> recipient.equals(task.assigneeId()) && now.isBefore(reminder.dueAt());
            case OVERDUE -> !now.isBefore(reminder.dueAt());
        };
    }

    private boolean isActive(UUID userId) {
        return directory.find(userId).map(DirectoryEntry::active).orElse(false);
    }

    private static void requireCurrentLease(OutboxRecord row, String claimToken, Instant now) {
        if (row.state() != OutboxState.LEASED || !tokenMatches(row, claimToken) || row.leaseUntil() == null
                || !now.isBefore(row.leaseUntil())) {
            throw new ApiException(ProblemCode.STALE_VERSION, "The claim is no longer current.");
        }
    }

    private static boolean tokenMatches(OutboxRecord row, String claimToken) {
        return row.claimToken() != null && claimToken != null && !claimToken.isEmpty()
                && MessageDigest.isEqual(row.claimToken().getBytes(StandardCharsets.UTF_8),
                        claimToken.getBytes(StandardCharsets.UTF_8));
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return TOKENS.encodeToString(bytes);
    }

    /** A leased event as the worker sees it: the v1 envelope plus its fencing token. */
    public record ClaimedEvent(
            long eventId,
            long taskId,
            String eventType,
            int schemaVersion,
            UUID actorId,
            List<UUID> recipientIds,
            Instant occurredAt,
            Reminder reminder,
            String claimToken,
            Instant leaseUntil) {
    }

    /**
     * The recipients of an event that are applicable now ({@code recipients}) and the original
     * recipients that are not ({@code suppressed}); together they are exactly the original list.
     */
    public record ResolvedEvent(long eventId, String eventType, Reminder reminder, List<UUID> recipients,
            List<UUID> suppressed) {
    }
}
