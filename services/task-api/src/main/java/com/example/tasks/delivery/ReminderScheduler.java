package com.example.tasks.delivery;

import com.example.tasks.directory.DirectoryRepository;
import com.example.tasks.directory.DirectoryRepository.DirectoryEntry;
import com.example.tasks.domain.Task;
import com.example.tasks.persistence.TaskRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Generates due-soon and overdue reminder events from current task state (T091;
 * contracts/delivery.md "Task reminder evaluation"). Runs at least every
 * {@link #EVALUATION_INTERVAL} through {@link ReminderSchedule} and on demand through the internal
 * {@code POST /internal/v1/reminders/evaluate}. After downtime it catches up against current task
 * state only: whatever is applicable now is generated, nothing obsolete is.
 *
 * <p>Rules the implementation must meet (tested by OutboxReminderServiceTest and
 * ReminderMatrixTest), evaluated per task under its row lock:
 * <ul>
 *   <li>Only open tasks with a deadline. Due-soon applies to the current assignee from
 *       {@link #DUE_SOON_LEAD} before the deadline until it passes; overdue applies to each current
 *       participant from the deadline on. A self-assigned task yields one recipient per type.
 *       Inactive recipients get nothing.</li>
 *   <li>A missing reminder identity is created together with a pending outbox event addressed to
 *       that one recipient (event type = the reminder's wire value, no actor).</li>
 *   <li>An existing identity is never generated again while outstanding or once DELIVERED. One whose
 *       event was acknowledged as SUPPRESSED is requeued with a new event ID when it is applicable
 *       again (restored deadline, reopening).</li>
 * </ul>
 */
@Service
@Transactional
public class ReminderScheduler {

    public static final Duration DUE_SOON_LEAD = Duration.ofHours(24);
    public static final Duration EVALUATION_INTERVAL = Duration.ofSeconds(30);
    public static final int BATCH = 500;

    private final DeliveryStore store;
    private final TaskRepository tasks;
    private final DirectoryRepository directory;
    private final Clock clock;

    public ReminderScheduler(DeliveryStore store, TaskRepository tasks, DirectoryRepository directory, Clock clock) {
        this.store = store;
        this.tasks = tasks;
        this.directory = directory;
        this.clock = clock;
    }

    /** One bounded evaluation pass; returns the IDs of the events it created. */
    public List<Long> evaluate() {
        Instant now = clock.instant();
        List<Long> created = new ArrayList<>();
        for (long taskId : store.reminderCandidates(now.plus(DUE_SOON_LEAD), BATCH)) {
            Optional<Task> locked = tasks.findForUpdate(taskId);
            if (locked.isEmpty() || !locked.get().status().isOpen() || locked.get().deadline() == null) {
                continue;
            }
            Task task = locked.get();
            Instant dueAt = task.deadline().dueAt();
            if (now.isBefore(dueAt.minus(DUE_SOON_LEAD))) {
                continue;
            }
            if (now.isBefore(dueAt)) {
                generate(task, task.assigneeId(), ReminderType.DUE_SOON, dueAt, now).ifPresent(created::add);
            } else {
                Stream.of(task.creatorId(), task.assigneeId()).distinct().forEach(recipient ->
                        generate(task, recipient, ReminderType.OVERDUE, dueAt, now).ifPresent(created::add));
            }
        }
        return created;
    }

    /**
     * Creates the reminder's identity and event, or requeues a suppressed one under the same
     * identity with a new event; an outstanding or delivered identity is left alone.
     */
    private Optional<Long> generate(Task task, UUID recipient, ReminderType type, Instant dueAt, Instant now) {
        if (!directory.find(recipient).map(DirectoryEntry::active).orElse(false)) {
            return Optional.empty();
        }
        Optional<ReminderIdentity> existing = store.findReminder(task.id(), recipient, type, dueAt);
        if (existing.isPresent() && existing.get().outcome() != RecipientOutcome.SUPPRESSED) {
            return Optional.empty();
        }
        OutboxRecord event = store.insert(OutboxRecord.pending(task.id(), type.wireValue(),
                TaskOutboxService.SCHEMA_VERSION, null, List.of(recipient), new Reminder(type, dueAt), now));
        store.saveReminder(new ReminderIdentity(task.id(), recipient, type, dueAt, event.eventId(), null, null));
        return Optional.of(event.eventId());
    }
}
