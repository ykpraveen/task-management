package com.example.tasks.delivery;

import static com.example.tasks.delivery.DeliveryFixtures.ASSIGNEE;
import static com.example.tasks.delivery.DeliveryFixtures.CREATOR;
import static com.example.tasks.delivery.DeliveryFixtures.REPLACEMENT;
import static com.example.tasks.delivery.DeliveryFixtures.START;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.example.tasks.delivery.DeliveryFixtures.Delivered;
import com.example.tasks.delivery.DeliveryFixtures.Fault;
import com.example.tasks.delivery.DeliveryFixtures.ReminderKey;
import com.example.tasks.delivery.DeliveryFixtures.SimulatedWorker;
import com.example.tasks.delivery.DeliveryFixtures.World;
import com.example.tasks.domain.Task;
import com.example.tasks.domain.TaskStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * SC-004: 100 deterministic, parameterized reminder cases with a controllable clock (T080).
 * Each case drives one task through a script (rescheduling, restoring a previously used deadline,
 * completion, reopening, reassignment, self-assignment, deadline removal, worker downtime and
 * repeated delivery attempts) while the scheduler and a simulated notification worker run every
 * 30 seconds, the evaluation interval required by contracts/delivery.md.
 *
 * <p>An oracle computed only from the script decides, at every tick, which reminders are
 * applicable: due-soon for the current active assignee from 24 hours before the deadline until it
 * passes, and overdue for each current active participant from the deadline on, only while the task
 * is open and the deadline is the reminder's. Every case asserts:
 * <ul>
 *   <li>no duplicates: each {@code (task, recipient, type, deadline)} reaches the inbox at most once;</li>
 *   <li>no unauthorized or obsolete deliveries: every delivery is applicable at the moment it is made;</li>
 *   <li>timeliness: a reminder that stays applicable for five minutes while delivery is running
 *       (counted from its trigger, or from recovery after downtime) has been delivered by then.</li>
 * </ul>
 */
class ReminderMatrixTest {

    static final Duration TICK = ReminderScheduler.EVALUATION_INTERVAL;
    static final Duration BOUND = Duration.ofMinutes(5);
    static final Duration DUE_SOON = Duration.ofHours(24);
    static final int CASES = 100;

    // ------------------------------------------------------------------ scripts

    enum Kind {
        FRESH, SHORT_NOTICE, RESCHEDULE, RESTORE, COMPLETION, REOPEN, REASSIGNMENT, SELF_ASSIGNMENT, REMOVAL, DOWNTIME
    }

    sealed interface Op {
    }

    record Reschedule(Duration due) implements Op {
    }

    record RemoveDeadline() implements Op {
    }

    record Complete() implements Op {
    }

    record Cancel() implements Op {
    }

    record Reopen() implements Op {
    }

    record Reassign(UUID assignee) implements Op {
    }

    record Step(Duration at, Op op) {
    }

    record Window(Duration from, Duration to) {
        boolean contains(Duration offset) {
            return offset.compareTo(from) >= 0 && offset.compareTo(to) < 0;
        }
    }

    /**
     * @param due initial deadline as an offset from START, or null for an undated task
     * @param faults how the worker fails on each new event before it succeeds
     */
    record Scenario(int number, Kind kind, UUID creator, UUID assignee, Duration due, List<Step> steps,
            List<Window> downtime, List<Fault> faults) {

        Duration end() {
            Duration last = due == null ? Duration.ZERO : due;
            for (Step step : steps) {
                last = max(last, step.at());
                if (step.op() instanceof Reschedule r) {
                    last = max(last, r.due());
                }
            }
            for (Window window : downtime) {
                last = max(last, window.to());
            }
            return last.plus(Duration.ofHours(1));
        }

        @Override
        public String toString() {
            return "case %03d %s due=%s steps=%s downtime=%s faults=%s".formatted(number, kind, hours(due),
                    steps.stream().map(s -> hours(s.at()) + ":" + describe(s.op())).toList(),
                    downtime.stream().map(w -> hours(w.from()) + ".." + hours(w.to())).toList(), faults);
        }
    }

    static Stream<Arguments> cases() {
        return IntStream.range(0, CASES).mapToObj(i -> Arguments.of(scenario(i)));
    }

    /** Case {@code i}: kind {@code i % 10}, offsets from a seeded generator, faults on every other decade. */
    static Scenario scenario(int i) {
        Random random = new Random(4_000L + i);
        Kind kind = Kind.values()[i % Kind.values().length];
        List<Fault> faults = (i / 10) % 2 == 1 ? FAULT_SEQUENCES.get(i % FAULT_SEQUENCES.size()) : List.of();
        List<Step> steps = new ArrayList<>();
        List<Window> downtime = new ArrayList<>();
        UUID creator = CREATOR;
        UUID assignee = ASSIGNEE;
        Duration due = minutes(random, 26 * 60, 50 * 60);

        switch (kind) {
            case FRESH -> {
            }
            case SHORT_NOTICE -> due = minutes(random, -180, 20 * 60);
            case RESCHEDULE -> {
                Duration at = minutes(random, 30, (int) due.minus(DUE_SOON).toMinutes() + 120);
                steps.add(new Step(at, new Reschedule(at.plus(minutes(random, 30, 40 * 60)))));
            }
            case RESTORE -> {
                // With faults, move the deadline one tick after the due-soon trigger, so the first
                // event is still undelivered and gets suppressed; restoring must then requeue it.
                Duration first = faults.isEmpty()
                        ? minutes(random, 30, (int) due.toMinutes() - 60)
                        : due.minus(DUE_SOON).plus(TICK);
                Duration second = first.plus(minutes(random, 1, 6 * 60));
                steps.add(new Step(first, new Reschedule(due.plus(minutes(random, 60, 30 * 60)))));
                steps.add(new Step(second, new Reschedule(due)));
            }
            case COMPLETION -> steps.add(new Step(minutes(random, 30, (int) due.toMinutes() + 120), new Complete()));
            case REOPEN -> {
                // With faults, close one tick after the deadline, so the overdue events are
                // suppressed before delivery; reopening must then requeue them.
                Duration closed = faults.isEmpty() ? minutes(random, 30, (int) due.toMinutes() + 60) : due.plus(TICK);
                steps.add(new Step(closed, random.nextBoolean() ? new Complete() : new Cancel()));
                steps.add(new Step(closed.plus(minutes(random, 1, 4 * 60)), new Reopen()));
            }
            case REASSIGNMENT -> {
                Duration first = minutes(random, 30, (int) due.toMinutes() + 30);
                steps.add(new Step(first, new Reassign(REPLACEMENT)));
                if (random.nextBoolean()) {
                    steps.add(new Step(first.plus(minutes(random, 1, 3 * 60)), new Reassign(ASSIGNEE)));
                }
            }
            case SELF_ASSIGNMENT -> {
                assignee = CREATOR;
                if (random.nextBoolean()) {
                    Duration at = minutes(random, 30, (int) due.toMinutes() - 30);
                    steps.add(new Step(at, new Reschedule(at.plus(minutes(random, 10, 20 * 60)))));
                }
            }
            case REMOVAL -> {
                Duration removed = minutes(random, 30, (int) due.toMinutes() + 30);
                steps.add(new Step(removed, new RemoveDeadline()));
                if (random.nextBoolean()) {
                    Duration again = removed.plus(minutes(random, 1, 3 * 60));
                    steps.add(new Step(again, new Reschedule(again.plus(minutes(random, -60, 30 * 60)))));
                }
            }
            case DOWNTIME -> {
                Duration trigger = random.nextBoolean() ? due.minus(DUE_SOON) : due;
                Duration from = trigger.minus(minutes(random, 1, 120));
                downtime.add(new Window(from, trigger.plus(minutes(random, 1, 26 * 60))));
                if (faults.isEmpty()) {
                    faults = List.of(Fault.CRASH_AFTER_CLAIM);
                }
            }
        }
        steps.sort(Comparator.comparing(Step::at));
        return new Scenario(i, kind, creator, assignee, due, List.copyOf(steps), List.copyOf(downtime), faults);
    }

    static final List<List<Fault>> FAULT_SEQUENCES = List.of(
            List.of(Fault.CRASH_AFTER_CLAIM),
            List.of(Fault.LOSE_ACK),
            List.of(Fault.RETRYABLE_FAILURE, Fault.RETRYABLE_FAILURE, Fault.RETRYABLE_FAILURE),
            List.of(Fault.CRASH_AFTER_CLAIM, Fault.LOSE_ACK),
            List.of(Fault.RETRYABLE_FAILURE, Fault.CRASH_AFTER_CLAIM, Fault.LOSE_ACK));

    // ------------------------------------------------------------------ the matrix

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void everyEligibleReminderArrivesOnceWithinFiveMinutesAndNothingElseArrives(Scenario scenario) {
        World world = new World();
        SimulatedWorker worker = new SimulatedWorker(world);
        worker.failNewEventsWith(scenario.faults());
        Task task = world.task(scenario.creator(), scenario.assignee(),
                scenario.due() == null ? null : START.plus(scenario.due()));
        long taskId = task.id();

        Map<ReminderKey, Instant> applicableSince = new HashMap<>();
        Set<ReminderKey> delivered = new HashSet<>();
        int seen = 0;
        int nextStep = 0;
        Instant upSince = START;
        boolean wasDown = false;
        Duration end = scenario.end();

        for (Duration offset = Duration.ZERO; offset.compareTo(end) <= 0; offset = offset.plus(TICK)) {
            world.clock.set(START.plus(offset));
            Instant now = world.now();
            while (nextStep < scenario.steps().size() && scenario.steps().get(nextStep).at().compareTo(offset) <= 0) {
                apply(world, taskId, scenario.steps().get(nextStep++).op());
            }

            Duration at = offset;
            boolean down = scenario.downtime().stream().anyMatch(w -> w.contains(at));
            if (!down) {
                if (wasDown) {
                    upSince = now;
                }
                world.scheduler.evaluate();
                worker.drain();
            }
            wasDown = down;

            Set<ReminderKey> applicable = applicable(world, world.current(taskId), now);
            applicableSince.keySet().retainAll(applicable);
            for (ReminderKey key : applicable) {
                applicableSince.putIfAbsent(key, now);
            }

            List<Delivered> inbox = worker.reminders(taskId);
            for (Delivered d : inbox.subList(seen, inbox.size())) {
                if (!delivered.add(d.key())) {
                    fail("%s: duplicate delivery of %s at %s", scenario, d.key(), hours(offset));
                }
                if (!applicable.contains(d.key())) {
                    fail("%s: delivered %s at %s although it was not applicable", scenario, d.key(), hours(offset));
                }
            }
            seen = inbox.size();

            if (!down) {
                for (Map.Entry<ReminderKey, Instant> entry : applicableSince.entrySet()) {
                    Instant clockStart = entry.getValue().isAfter(upSince) ? entry.getValue() : upSince;
                    if (!delivered.contains(entry.getKey()) && Duration.between(clockStart, now).compareTo(BOUND) >= 0) {
                        fail("%s: %s applicable since %s was not delivered within five minutes (now %s)", scenario,
                                entry.getKey(), entry.getValue(), hours(offset));
                    }
                }
            }
        }

        assertThat(worker.inbox).as("only reminders for this task were generated")
                .allSatisfy(d -> assertThat(d.taskId()).isEqualTo(taskId));
        assertThat(new LinkedHashSet<>(worker.inbox.stream().map(Delivered::eventId).toList()))
                .as("one inbox entry per reminder event").hasSize(worker.inbox.size());
    }

    // ------------------------------------------------------------------ oracle and helpers

    /** Reminders applicable to {@code task} at {@code now}, from the rules alone. */
    static Set<ReminderKey> applicable(World world, Task task, Instant now) {
        Set<ReminderKey> keys = new HashSet<>();
        boolean open = task.status() == TaskStatus.TODO || task.status() == TaskStatus.IN_PROGRESS
                || task.status() == TaskStatus.BLOCKED;
        if (!open || task.deadline() == null) {
            return keys;
        }
        Instant due = task.deadline().dueAt();
        if (!now.isBefore(due.minus(DUE_SOON)) && now.isBefore(due) && world.active.get(task.assigneeId())) {
            keys.add(new ReminderKey(task.id(), task.assigneeId(), ReminderType.DUE_SOON, due));
        }
        if (!now.isBefore(due)) {
            for (UUID participant : new HashSet<>(List.of(task.creatorId(), task.assigneeId()))) {
                if (world.active.get(participant)) {
                    keys.add(new ReminderKey(task.id(), participant, ReminderType.OVERDUE, due));
                }
            }
        }
        return keys;
    }

    static void apply(World world, long taskId, Op op) {
        Task task = world.current(taskId);
        boolean open = task.status() == TaskStatus.TODO || task.status() == TaskStatus.IN_PROGRESS
                || task.status() == TaskStatus.BLOCKED;
        switch (op) {
            case Reschedule r -> world.reschedule(taskId, START.plus(r.due()));
            case RemoveDeadline r -> world.reschedule(taskId, null);
            case Complete c -> {
                if (open) {
                    world.complete(taskId);
                }
            }
            case Cancel c -> {
                if (open) {
                    world.cancel(taskId);
                }
            }
            case Reopen r -> {
                if (!open) {
                    world.reopen(taskId);
                }
            }
            case Reassign r -> world.reassign(taskId, r.assignee());
        }
    }

    static Duration minutes(Random random, int fromInclusive, int toExclusive) {
        return Duration.ofMinutes(fromInclusive + random.nextInt(Math.max(1, toExclusive - fromInclusive)));
    }

    static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    static String hours(Duration offset) {
        if (offset == null) {
            return "none";
        }
        long minutes = offset.toMinutes();
        return "%s%dh%02d".formatted(minutes < 0 ? "-" : "+", Math.abs(minutes) / 60, Math.abs(minutes) % 60);
    }

    static String describe(Op op) {
        return switch (op) {
            case Reschedule r -> "reschedule(" + hours(r.due()) + ")";
            case RemoveDeadline r -> "removeDeadline";
            case Complete c -> "complete";
            case Cancel c -> "cancel";
            case Reopen r -> "reopen";
            case Reassign r -> "reassign(" + (r.assignee().equals(REPLACEMENT) ? "replacement" : "assignee") + ")";
        };
    }
}
