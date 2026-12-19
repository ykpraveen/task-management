package com.example.tasks.delivery;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.tasks.directory.DirectoryRepository;
import com.example.tasks.directory.DirectoryRepository.DirectoryEntry;
import com.example.tasks.domain.Deadline;
import com.example.tasks.domain.Priority;
import com.example.tasks.domain.Task;
import com.example.tasks.domain.TaskStatus;
import com.example.tasks.persistence.TaskRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory stand-ins shared by OutboxReminderServiceTest and ReminderMatrixTest: a controllable
 * clock, task and delivery stores with the semantics documented on {@link TaskRepository} and
 * {@link DeliveryStore}, a mocked directory, and a simulated notification worker.
 */
final class DeliveryFixtures {

    static final Instant START = Instant.parse("2026-11-20T09:00:00Z");
    static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");

    static final UUID CREATOR = UUID.fromString("00000000-0000-4000-8000-00000000000c");
    static final UUID ASSIGNEE = UUID.fromString("00000000-0000-4000-8000-00000000000a");
    static final UUID REPLACEMENT = UUID.fromString("00000000-0000-4000-8000-00000000000b");
    static final UUID INACTIVE = UUID.fromString("00000000-0000-4000-8000-00000000000f");

    private DeliveryFixtures() {
    }

    /** Everything a delivery test needs, wired around one clock. */
    static final class World {
        final MutableClock clock = new MutableClock(START);
        final InMemoryTasks tasks = new InMemoryTasks();
        final InMemoryDeliveryStore store = new InMemoryDeliveryStore().withTasks(tasks);
        final Map<UUID, Boolean> active = new HashMap<>();
        final DirectoryRepository directory = mock(DirectoryRepository.class);
        final TaskOutboxService outbox;
        final ReminderScheduler scheduler;

        World() {
            active.put(CREATOR, true);
            active.put(ASSIGNEE, true);
            active.put(REPLACEMENT, true);
            active.put(INACTIVE, false);
            when(directory.find(any())).thenAnswer(call -> {
                UUID id = call.getArgument(0);
                Boolean isActive = active.get(id);
                return isActive == null
                        ? Optional.empty()
                        : Optional.of(new DirectoryEntry(id, "User " + id.toString().substring(34), id + "@example.test",
                                isActive, BERLIN));
            });
            outbox = new TaskOutboxService(store, tasks, directory, clock);
            scheduler = new ReminderScheduler(store, tasks, directory, clock);
        }

        Instant now() {
            return clock.instant();
        }

        /** An open task created now, with an optional deadline. */
        Task task(UUID creator, UUID assignee, Instant dueAt) {
            Instant now = now();
            return tasks.insert(new Task(null, creator, assignee, "Synthetic task", "", Priority.NORMAL, TaskStatus.TODO,
                    dueAt == null ? null : new Deadline(dueAt, BERLIN), null, null, now, now, null, 1));
        }

        Task current(long taskId) {
            return tasks.find(taskId).orElseThrow();
        }

        Task reschedule(long taskId, Instant dueAt) {
            Task task = current(taskId);
            return save(task.withDeadline(dueAt == null ? null : new Deadline(dueAt, BERLIN)));
        }

        Task complete(long taskId) {
            return save(current(taskId).withStatus(TaskStatus.DONE, null, null, now()));
        }

        Task cancel(long taskId) {
            return save(current(taskId).withStatus(TaskStatus.CANCELLED, null, "No longer needed", null));
        }

        Task reopen(long taskId) {
            return save(current(taskId).withStatus(TaskStatus.TODO, null, null, null));
        }

        Task reassign(long taskId, UUID assignee) {
            return save(current(taskId).withAssignee(assignee));
        }

        /** An event as T089 writes it, for claim/ack tests that are not about reminders. */
        OutboxRecord event(Task task, String eventType, UUID actor, List<UUID> recipients) {
            return store.insert(OutboxRecord.pending(task.id(), eventType, 1, actor, recipients, null, now()));
        }

        private Task save(Task changed) {
            Task next = changed.nextVersion(now());
            tasks.update(next);
            return next;
        }
    }

    /** One reminder delivered into the (simulated) inbox. */
    record Delivered(long eventId, long taskId, UUID recipient, ReminderType type, Instant dueAt, Instant at) {
        ReminderKey key() {
            return new ReminderKey(taskId, recipient, type, dueAt);
        }
    }

    record ReminderKey(long taskId, UUID recipient, ReminderType type, Instant dueAt) {
    }

    /** How the simulated worker misbehaves on its next attempts at an event. */
    enum Fault {
        /** Claims, then disappears without ack or retry: the lease must expire. */
        CRASH_AFTER_CLAIM,
        /** Commits the inbox, then loses the acknowledgment. */
        LOSE_ACK,
        /** Reports a retryable failure. */
        RETRYABLE_FAILURE
    }

    /**
     * The notification side as the task API sees it: claims a batch, resolves each event, commits
     * inbox entries for applicable recipients and acknowledges with per-recipient outcomes. Like
     * the real consumer, a redelivered event replays the outcomes stored on first consumption.
     */
    static final class SimulatedWorker {
        private final World world;
        final List<Delivered> inbox = new ArrayList<>();
        private final Map<Long, Map<UUID, RecipientOutcome>> consumed = new HashMap<>();
        private final Map<Long, List<Fault>> faults = new HashMap<>();
        private final List<Fault> faultsForNewEvents = new ArrayList<>();

        SimulatedWorker(World world) {
            this.world = world;
        }

        /** Every event seen for the first time fails with these faults, in order, before succeeding. */
        void failNewEventsWith(List<Fault> sequence) {
            faultsForNewEvents.clear();
            faultsForNewEvents.addAll(sequence);
        }

        /** Claims and processes batches until nothing is claimable now. */
        void drain() {
            for (int round = 0; round < 50; round++) {
                List<TaskOutboxService.ClaimedEvent> batch = world.outbox.claim("worker-1", TaskOutboxService.MAX_BATCH);
                if (batch.isEmpty()) {
                    return;
                }
                batch.forEach(this::process);
            }
            throw new AssertionError("drain did not settle");
        }

        private void process(TaskOutboxService.ClaimedEvent event) {
            List<Fault> pending = faults.computeIfAbsent(event.eventId(), id -> new ArrayList<>(faultsForNewEvents));
            Fault fault = pending.isEmpty() ? null : pending.removeFirst();
            if (fault == Fault.CRASH_AFTER_CLAIM) {
                return;
            }
            if (fault == Fault.RETRYABLE_FAILURE) {
                world.outbox.retry(event.eventId(), event.claimToken(), "smtp_unavailable");
                return;
            }
            Map<UUID, RecipientOutcome> outcomes = consumed.get(event.eventId());
            if (outcomes == null) {
                TaskOutboxService.ResolvedEvent resolved = world.outbox.resolve(event.eventId(), event.claimToken());
                outcomes = new LinkedHashMap<>();
                for (UUID recipient : resolved.recipients()) {
                    outcomes.put(recipient, RecipientOutcome.DELIVERED);
                    Reminder reminder = event.reminder();
                    inbox.add(new Delivered(event.eventId(), event.taskId(), recipient,
                            reminder == null ? null : reminder.type(), reminder == null ? null : reminder.dueAt(),
                            world.now()));
                }
                for (UUID recipient : resolved.suppressed()) {
                    outcomes.put(recipient, RecipientOutcome.SUPPRESSED);
                }
                consumed.put(event.eventId(), outcomes);
            }
            if (fault == Fault.LOSE_ACK) {
                return;
            }
            world.outbox.acknowledge(event.eventId(), event.claimToken(), outcomes);
        }

        List<Delivered> reminders(long taskId) {
            return inbox.stream().filter(d -> d.taskId() == taskId && d.type() != null).toList();
        }
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        void set(Instant instant) {
            now = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    static final class InMemoryTasks implements TaskRepository {
        final Map<Long, Task> rows = new HashMap<>();
        final AtomicLong ids = new AtomicLong(100);

        @Override
        public Task insert(Task task) {
            Task stored = task.withId(ids.incrementAndGet());
            rows.put(stored.id(), stored);
            return stored;
        }

        @Override
        public Optional<Task> find(long id) {
            return Optional.ofNullable(rows.get(id));
        }

        @Override
        public Optional<Task> findForUpdate(long id) {
            return find(id);
        }

        @Override
        public void update(Task task) {
            if (!rows.containsKey(task.id())) {
                throw new IllegalStateException("no task " + task.id());
            }
            rows.put(task.id(), task);
        }
    }

    /** Implements the {@link DeliveryStore} contract over maps; locking is a no-op in one thread. */
    static final class InMemoryDeliveryStore implements DeliveryStore {
        final Map<Long, OutboxRecord> events = new LinkedHashMap<>();
        final Map<ReminderKey, ReminderIdentity> reminders = new LinkedHashMap<>();
        final AtomicLong ids = new AtomicLong(9_007_199_254_740_990L);
        private InMemoryTasks tasks;

        /** Lets reminderCandidates see the task rows, as the SQL join would. */
        InMemoryDeliveryStore withTasks(InMemoryTasks source) {
            this.tasks = source;
            return this;
        }

        @Override
        public OutboxRecord insert(OutboxRecord record) {
            if (record.eventId() != null) {
                throw new IllegalArgumentException("a new outbox event has no ID");
            }
            OutboxRecord stored = record.withEventId(ids.incrementAndGet());
            events.put(stored.eventId(), stored);
            return stored;
        }

        @Override
        public Optional<OutboxRecord> findForUpdate(long eventId) {
            return Optional.ofNullable(events.get(eventId));
        }

        @Override
        public List<OutboxRecord> lockClaimable(Instant now, int limit) {
            return events.values().stream()
                    .filter(e -> (e.state() == OutboxState.PENDING && !e.availableAt().isAfter(now))
                            || (e.state() == OutboxState.LEASED && !e.leaseUntil().isAfter(now)))
                    .sorted(Comparator.comparing(OutboxRecord::availableAt).thenComparing(OutboxRecord::eventId))
                    .limit(limit)
                    .toList();
        }

        @Override
        public void update(OutboxRecord record) {
            if (!events.containsKey(record.eventId())) {
                throw new IllegalStateException("no event " + record.eventId());
            }
            events.put(record.eventId(), record);
        }

        @Override
        public Optional<ReminderIdentity> findReminder(long taskId, UUID recipientId, ReminderType type, Instant dueAt) {
            return Optional.ofNullable(reminders.get(new ReminderKey(taskId, recipientId, type, dueAt)));
        }

        @Override
        public void saveReminder(ReminderIdentity identity) {
            reminders.put(new ReminderKey(identity.taskId(), identity.recipientId(), identity.type(), identity.dueAt()),
                    identity);
        }

        @Override
        public List<Long> reminderCandidates(Instant horizon, int limit) {
            Set<TaskStatus> open = Set.of(TaskStatus.TODO, TaskStatus.IN_PROGRESS, TaskStatus.BLOCKED);
            return tasks.rows.values().stream()
                    .filter(t -> open.contains(t.status()) && t.deadline() != null && !t.deadline().dueAt().isAfter(horizon))
                    .sorted(Comparator.comparing((Task t) -> t.deadline().dueAt()).thenComparing(Task::id))
                    .limit(limit)
                    .map(Task::id)
                    .toList();
        }

        List<OutboxRecord> reminderEvents(long taskId) {
            return events.values().stream().filter(e -> e.taskId() == taskId && e.reminder() != null).toList();
        }

        Set<Long> eventIds() {
            return new HashSet<>(events.keySet());
        }
    }
}
