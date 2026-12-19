package com.example.tasks.delivery;

import static com.example.tasks.delivery.DeliveryFixtures.ASSIGNEE;
import static com.example.tasks.delivery.DeliveryFixtures.CREATOR;
import static com.example.tasks.delivery.DeliveryFixtures.INACTIVE;
import static com.example.tasks.delivery.DeliveryFixtures.REPLACEMENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;

import com.example.tasks.delivery.DeliveryFixtures.Delivered;
import com.example.tasks.delivery.DeliveryFixtures.SimulatedWorker;
import com.example.tasks.delivery.DeliveryFixtures.World;
import com.example.tasks.delivery.TaskOutboxService.ClaimedEvent;
import com.example.tasks.delivery.TaskOutboxService.ResolvedEvent;
import com.example.tasks.domain.Task;
import com.example.tasks.operations.ApiException;
import com.example.tasks.operations.ProblemCode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Outbox leases, fencing tokens, bounded retries, recipient resolution and reminder generation
 * with a controllable clock (T079; contracts/delivery.md "Durable task events", contracts/http-api.md
 * "Internal task API", data-model.md TaskOutbox and ReminderIdentity).
 *
 * <p>Contract assumed for T087–T091 (see {@link TaskOutboxService} and {@link ReminderScheduler}):
 * claims lease for 60 seconds with fresh unpredictable tokens and count attempts; ack, retry and
 * resolve need the current token and an unexpired lease, else STALE_VERSION (409); retries back off
 * {@code min(2^(attempts-1) s, 60 s)} and fail after 10 attempts; reminders use persistent
 * identities that are never deleted, never generated twice once delivered, and requeued with a new
 * event ID only after a suppressed outcome.
 */
class OutboxReminderServiceTest {

    World world;
    SimulatedWorker worker;

    @BeforeEach
    void wire() {
        world = new World();
        worker = new SimulatedWorker(world);
    }

    Task delegated() {
        return world.task(CREATOR, ASSIGNEE, null);
    }

    OutboxRecord assigned(Task task) {
        return world.event(task, "task_assigned", CREATOR, List.of(ASSIGNEE));
    }

    OutboxRecord stored(long eventId) {
        return world.store.events.get(eventId);
    }

    static void assertProblem(Runnable call, ProblemCode code) {
        ApiException thrown = catchThrowableOfType(ApiException.class, call::run);
        assertThat(thrown).as("expected %s", code).isNotNull();
        assertThat(thrown.code()).isEqualTo(code);
    }

    // ------------------------------------------------------------------ leases

    @Nested
    class Leases {

        @Test
        void claimLeasesAvailableEventsFor60SecondsWithUniqueTokens() {
            Task task = delegated();
            List<Long> ids = List.of(assigned(task).eventId(), assigned(task).eventId(), assigned(task).eventId());

            List<ClaimedEvent> claimed = world.outbox.claim("worker-1", 10);

            assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactlyElementsOf(ids);
            assertThat(claimed).extracting(ClaimedEvent::leaseUntil).containsOnly(world.now().plusSeconds(60));
            assertThat(claimed).extracting(ClaimedEvent::claimToken).doesNotContainNull().doesNotHaveDuplicates()
                    .allSatisfy(token -> assertThat(token).hasSizeGreaterThanOrEqualTo(22));
            for (ClaimedEvent event : claimed) {
                OutboxRecord row = stored(event.eventId());
                assertThat(row.state()).isEqualTo(OutboxState.LEASED);
                assertThat(row.claimToken()).isEqualTo(event.claimToken());
                assertThat(row.attemptCount()).isEqualTo(1);
            }
        }

        @Test
        void claimCarriesTheEnvelopeWithoutTaskText() {
            Task task = delegated();
            OutboxRecord event = assigned(task);

            ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();

            assertThat(claimed.taskId()).isEqualTo(task.id());
            assertThat(claimed.eventType()).isEqualTo("task_assigned");
            assertThat(claimed.schemaVersion()).isEqualTo(1);
            assertThat(claimed.actorId()).isEqualTo(CREATOR);
            assertThat(claimed.recipientIds()).containsExactly(ASSIGNEE);
            assertThat(claimed.occurredAt()).isEqualTo(event.createdAt());
            assertThat(claimed.reminder()).isNull();
            assertThat(claimed.toString()).doesNotContain(task.title());
        }

        @Test
        void leasedAndNotYetAvailableEventsAreNotClaimed() {
            Task task = delegated();
            assigned(task);
            OutboxRecord later = world.store.insert(OutboxRecord.pending(task.id(), "task_assigned", 1, CREATOR,
                    List.of(ASSIGNEE), null, world.now().plusSeconds(30)));

            assertThat(world.outbox.claim("worker-1", 10)).hasSize(1);
            assertThat(world.outbox.claim("worker-2", 10)).isEmpty();

            world.clock.advance(Duration.ofSeconds(30));
            assertThat(world.outbox.claim("worker-2", 10)).extracting(ClaimedEvent::eventId).containsExactly(later.eventId());
        }

        @Test
        void batchesAreBoundedTo100() {
            Task task = delegated();
            for (int i = 0; i < 150; i++) {
                assigned(task);
            }

            assertThat(world.outbox.claim("worker-1", 100)).hasSize(100);
            assertThat(world.outbox.claim("worker-1", 100)).hasSize(50);
        }

        @ParameterizedTest
        @ValueSource(ints = {0, -1, 101, 1000})
        void rejectsBatchSizesOutside1To100(int size) {
            assertProblem(() -> world.outbox.claim("worker-1", size), ProblemCode.VALIDATION_FAILED);
        }

        @Test
        void anAbandonedLeaseIsReclaimedWithANewTokenAfterItExpires() {
            OutboxRecord event = assigned(delegated());
            ClaimedEvent first = world.outbox.claim("worker-1", 10).getFirst();

            world.clock.advance(Duration.ofSeconds(59));
            assertThat(world.outbox.claim("worker-2", 10)).isEmpty();

            world.clock.advance(Duration.ofSeconds(1));
            ClaimedEvent second = world.outbox.claim("worker-2", 10).getFirst();
            assertThat(second.eventId()).isEqualTo(event.eventId());
            assertThat(second.claimToken()).isNotEqualTo(first.claimToken());
            assertThat(second.leaseUntil()).isEqualTo(world.now().plusSeconds(60));
            assertThat(stored(event.eventId()).attemptCount()).isEqualTo(2);
        }

        @Test
        void sameWorkerIdStillGetsDistinctTokens() {
            assigned(delegated());
            String first = world.outbox.claim("worker-1", 1).getFirst().claimToken();
            world.clock.advance(Duration.ofSeconds(60));
            String second = world.outbox.claim("worker-1", 1).getFirst().claimToken();
            assertThat(second).isNotEqualTo(first);
        }
    }

    // ------------------------------------------------------------------ fencing

    @Nested
    class Fencing {

        @Test
        void ackWithTheCurrentTokenAcknowledgesAndRecordsOutcomes() {
            OutboxRecord event = assigned(delegated());
            ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();

            world.outbox.acknowledge(event.eventId(), claimed.claimToken(), Map.of(ASSIGNEE, RecipientOutcome.DELIVERED));

            OutboxRecord row = stored(event.eventId());
            assertThat(row.state()).isEqualTo(OutboxState.ACKNOWLEDGED);
            assertThat(row.outcomes()).containsExactlyEntriesOf(Map.of(ASSIGNEE, RecipientOutcome.DELIVERED));
            assertThat(world.outbox.claim("worker-1", 10)).isEmpty();
        }

        @Test
        void repeatingAnAckWithTheSameTokenIsANoOp() {
            OutboxRecord event = assigned(delegated());
            ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();
            Map<UUID, RecipientOutcome> outcomes = Map.of(ASSIGNEE, RecipientOutcome.DELIVERED);

            world.outbox.acknowledge(event.eventId(), claimed.claimToken(), outcomes);
            OutboxRecord afterFirst = stored(event.eventId());
            world.clock.advance(Duration.ofMinutes(5));
            world.outbox.acknowledge(event.eventId(), claimed.claimToken(), outcomes);

            assertThat(stored(event.eventId())).isEqualTo(afterFirst);
        }

        @Test
        void aWorkerWhoseLeaseWasTakenOverCannotAckRetryOrResolve() {
            OutboxRecord event = assigned(delegated());
            ClaimedEvent stale = world.outbox.claim("worker-1", 1).getFirst();
            world.clock.advance(Duration.ofSeconds(61));
            ClaimedEvent current = world.outbox.claim("worker-2", 1).getFirst();

            assertProblem(() -> world.outbox.acknowledge(event.eventId(), stale.claimToken(),
                    Map.of(ASSIGNEE, RecipientOutcome.DELIVERED)), ProblemCode.STALE_VERSION);
            assertProblem(() -> world.outbox.retry(event.eventId(), stale.claimToken(), "smtp_unavailable"),
                    ProblemCode.STALE_VERSION);
            assertProblem(() -> world.outbox.resolve(event.eventId(), stale.claimToken()), ProblemCode.STALE_VERSION);

            OutboxRecord row = stored(event.eventId());
            assertThat(row.state()).isEqualTo(OutboxState.LEASED);
            assertThat(row.claimToken()).isEqualTo(current.claimToken());
            world.outbox.acknowledge(event.eventId(), current.claimToken(), Map.of(ASSIGNEE, RecipientOutcome.DELIVERED));
            assertThat(stored(event.eventId()).state()).isEqualTo(OutboxState.ACKNOWLEDGED);
        }

        @Test
        void anExpiredLeaseCannotBeAckedEvenBeforeAnotherWorkerClaimsIt() {
            OutboxRecord event = assigned(delegated());
            ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();
            world.clock.advance(Duration.ofSeconds(60));

            assertProblem(() -> world.outbox.acknowledge(event.eventId(), claimed.claimToken(),
                    Map.of(ASSIGNEE, RecipientOutcome.DELIVERED)), ProblemCode.STALE_VERSION);
            assertThat(stored(event.eventId()).state()).isEqualTo(OutboxState.LEASED);
        }

        @Test
        void aGuessedOrMissingTokenIsRejected() {
            OutboxRecord event = assigned(delegated());
            world.outbox.claim("worker-1", 1);

            assertProblem(() -> world.outbox.acknowledge(event.eventId(), "guess",
                    Map.of(ASSIGNEE, RecipientOutcome.DELIVERED)), ProblemCode.STALE_VERSION);
            assertProblem(() -> world.outbox.resolve(event.eventId(), ""), ProblemCode.STALE_VERSION);
        }

        @Test
        void anUnclaimedEventCannotBeAcked() {
            OutboxRecord event = assigned(delegated());
            assertProblem(() -> world.outbox.acknowledge(event.eventId(), "any-token",
                    Map.of(ASSIGNEE, RecipientOutcome.DELIVERED)), ProblemCode.STALE_VERSION);
        }

        @Test
        void unknownEventsAreNotFound() {
            assertProblem(() -> world.outbox.acknowledge(42L, "token", Map.of()), ProblemCode.NOT_FOUND);
            assertProblem(() -> world.outbox.retry(42L, "token", "smtp_unavailable"), ProblemCode.NOT_FOUND);
            assertProblem(() -> world.outbox.resolve(42L, "token"), ProblemCode.NOT_FOUND);
        }

        @Test
        void outcomesMustCoverExactlyTheOriginalRecipients() {
            OutboxRecord event = assigned(delegated());
            ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();

            assertProblem(() -> world.outbox.acknowledge(event.eventId(), claimed.claimToken(),
                    Map.of(ASSIGNEE, RecipientOutcome.DELIVERED, REPLACEMENT, RecipientOutcome.DELIVERED)),
                    ProblemCode.VALIDATION_FAILED);
            assertProblem(() -> world.outbox.acknowledge(event.eventId(), claimed.claimToken(), Map.of()),
                    ProblemCode.VALIDATION_FAILED);
            assertThat(stored(event.eventId()).state()).isEqualTo(OutboxState.LEASED);
        }
    }

    // ------------------------------------------------------------------ bounded retries

    @Nested
    class BoundedRetries {

        @Test
        void retriesBackOffExponentiallyUpTo60SecondsAndFailAfterTenAttempts() {
            OutboxRecord event = assigned(delegated());
            List<Duration> delays = new ArrayList<>();

            for (int attempt = 1; attempt <= 9; attempt++) {
                ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();
                world.outbox.retry(event.eventId(), claimed.claimToken(), "smtp_unavailable");
                OutboxRecord row = stored(event.eventId());
                assertThat(row.state()).isEqualTo(OutboxState.PENDING);
                assertThat(row.attemptCount()).isEqualTo(attempt);
                delays.add(Duration.between(world.now(), row.availableAt()));
                assertThat(world.outbox.claim("worker-1", 1)).as("not before its backoff").isEmpty();
                world.clock.set(row.availableAt());
            }
            assertThat(delays).extracting(Duration::toSeconds).containsExactly(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L, 60L);

            ClaimedEvent last = world.outbox.claim("worker-1", 1).getFirst();
            world.outbox.retry(event.eventId(), last.claimToken(), "smtp_unavailable");

            OutboxRecord failed = stored(event.eventId());
            assertThat(failed.state()).isEqualTo(OutboxState.FAILED);
            assertThat(failed.attemptCount()).isEqualTo(TaskOutboxService.MAX_ATTEMPTS);
            assertThat(failed.lastError()).isEqualTo("smtp_unavailable");
            world.clock.advance(Duration.ofDays(1));
            assertThat(world.outbox.claim("worker-1", 10)).as("failed events are retained, not claimed").isEmpty();
        }

        @Test
        void aWorkerThatKeepsCrashingExhaustsTheAttemptsToo() {
            OutboxRecord event = assigned(delegated());
            for (int attempt = 1; attempt <= TaskOutboxService.MAX_ATTEMPTS; attempt++) {
                assertThat(world.outbox.claim("worker-1", 1)).hasSize(1);
                world.clock.advance(TaskOutboxService.LEASE);
            }

            assertThat(world.outbox.claim("worker-1", 1)).isEmpty();
            OutboxRecord failed = stored(event.eventId());
            assertThat(failed.state()).isEqualTo(OutboxState.FAILED);
            assertThat(failed.lastError()).isEqualTo("lease_expired");
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "SMTP", "connection refused", "error: password=hunter2", "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"})
        void failureCodesMustBeSanitizedIdentifiers(String code) {
            OutboxRecord event = assigned(delegated());
            ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();

            assertProblem(() -> world.outbox.retry(event.eventId(), claimed.claimToken(), code),
                    ProblemCode.VALIDATION_FAILED);
            assertThat(stored(event.eventId()).state()).isEqualTo(OutboxState.LEASED);
        }

        @Test
        void anAcknowledgedEventCannotBeRetried() {
            OutboxRecord event = assigned(delegated());
            ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();
            world.outbox.acknowledge(event.eventId(), claimed.claimToken(), Map.of(ASSIGNEE, RecipientOutcome.DELIVERED));

            assertProblem(() -> world.outbox.retry(event.eventId(), claimed.claimToken(), "smtp_unavailable"),
                    ProblemCode.STALE_VERSION);
            assertThat(stored(event.eventId()).state()).isEqualTo(OutboxState.ACKNOWLEDGED);
        }
    }

    // ------------------------------------------------------------------ resolve

    @Nested
    class Resolve {

        @Test
        void currentParticipantsStayRecipients() {
            OutboxRecord event = assigned(delegated());
            ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();

            ResolvedEvent resolved = world.outbox.resolve(event.eventId(), claimed.claimToken());

            assertThat(resolved.recipients()).containsExactly(ASSIGNEE);
            assertThat(resolved.suppressed()).isEmpty();
        }

        @Test
        void reassignmentRemovesTheOldAssigneeAndNeverAddsTheNewOne() {
            Task task = delegated();
            OutboxRecord event = assigned(task);
            world.reassign(task.id(), REPLACEMENT);
            ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();

            ResolvedEvent resolved = world.outbox.resolve(event.eventId(), claimed.claimToken());

            assertThat(resolved.recipients()).isEmpty();
            assertThat(resolved.suppressed()).containsExactly(ASSIGNEE);
        }

        @Test
        void inactiveRecipientsAreSuppressed() {
            Task task = world.task(CREATOR, INACTIVE, null);
            OutboxRecord event = world.event(task, "task_assigned", CREATOR, List.of(INACTIVE));
            ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();

            ResolvedEvent resolved = world.outbox.resolve(event.eventId(), claimed.claimToken());

            assertThat(resolved.recipients()).isEmpty();
            assertThat(resolved.suppressed()).containsExactly(INACTIVE);
        }

        @Test
        void aDeactivatedParticipantIsSuppressedUntilReactivated() {
            OutboxRecord event = assigned(delegated());
            world.active.put(ASSIGNEE, false);
            ClaimedEvent claimed = world.outbox.claim("worker-1", 1).getFirst();
            assertThat(world.outbox.resolve(event.eventId(), claimed.claimToken()).recipients()).isEmpty();
        }
    }

    // ------------------------------------------------------------------ reminders

    @Nested
    class Reminders {

        Task dueIn(Duration lead, UUID creator, UUID assignee) {
            return world.task(creator, assignee, world.now().plus(lead));
        }

        List<Delivered> deliveredFor(Task task) {
            return worker.reminders(task.id());
        }

        void tick() {
            world.scheduler.evaluate();
            worker.drain();
        }

        @Test
        void dueSoonGoesOnlyToTheAssigneeFrom24HoursBefore() {
            Task task = dueIn(Duration.ofHours(30), CREATOR, ASSIGNEE);
            tick();
            assertThat(deliveredFor(task)).isEmpty();

            world.clock.advance(Duration.ofHours(6));
            tick();

            assertThat(deliveredFor(task)).singleElement().satisfies(d -> {
                assertThat(d.recipient()).isEqualTo(ASSIGNEE);
                assertThat(d.type()).isEqualTo(ReminderType.DUE_SOON);
                assertThat(d.dueAt()).isEqualTo(task.deadline().dueAt());
            });
            OutboxRecord event = world.store.reminderEvents(task.id()).getFirst();
            assertThat(event.eventType()).isEqualTo("due_soon");
            assertThat(event.actorId()).isNull();
            assertThat(event.recipientIds()).containsExactly(ASSIGNEE);
        }

        @Test
        void aDeadlineLessThan24HoursAwayGetsAnImmediateDueSoon() {
            Task task = dueIn(Duration.ofHours(3), CREATOR, ASSIGNEE);
            tick();
            assertThat(deliveredFor(task)).extracting(Delivered::type).containsExactly(ReminderType.DUE_SOON);
        }

        @Test
        void overdueGoesToEachCurrentParticipantOnce() {
            Task task = dueIn(Duration.ofMinutes(10), CREATOR, ASSIGNEE);
            tick();
            world.clock.advance(Duration.ofMinutes(10));
            for (int i = 0; i < 5; i++) {
                tick();
                world.clock.advance(Duration.ofSeconds(30));
            }

            assertThat(deliveredFor(task)).filteredOn(d -> d.type() == ReminderType.OVERDUE)
                    .extracting(Delivered::recipient).containsExactlyInAnyOrder(CREATOR, ASSIGNEE);
            assertThat(deliveredFor(task)).filteredOn(d -> d.type() == ReminderType.DUE_SOON)
                    .extracting(Delivered::recipient).containsExactly(ASSIGNEE);
        }

        @Test
        void repeatedEvaluationNeverDuplicatesAnOutstandingReminder() {
            Task task = dueIn(Duration.ofHours(2), CREATOR, ASSIGNEE);
            world.scheduler.evaluate();
            world.scheduler.evaluate();
            world.clock.advance(Duration.ofSeconds(30));
            world.scheduler.evaluate();

            assertThat(world.store.reminderEvents(task.id())).hasSize(1);
        }

        @Test
        void aSelfAssignedTaskGetsOneReminderPerTypeAndDeadline() {
            Task task = dueIn(Duration.ofHours(1), CREATOR, CREATOR);
            tick();
            world.clock.advance(Duration.ofHours(1));
            tick();
            world.clock.advance(Duration.ofHours(1));
            tick();

            assertThat(deliveredFor(task)).extracting(Delivered::recipient, Delivered::type).containsExactly(
                    tuple(CREATOR, ReminderType.DUE_SOON),
                    tuple(CREATOR, ReminderType.OVERDUE));
            assertThat(world.store.reminderEvents(task.id())).allSatisfy(e -> assertThat(e.recipientIds()).containsExactly(CREATOR));
        }

        @Test
        void afterDowntimeOnlyTheOverdueReminderIsGenerated() {
            Task task = dueIn(Duration.ofHours(30), CREATOR, ASSIGNEE);
            world.clock.advance(Duration.ofHours(31));
            tick();

            assertThat(deliveredFor(task)).extracting(Delivered::type).containsOnly(ReminderType.OVERDUE);
            assertThat(world.store.reminders.keySet()).noneMatch(k -> k.type() == ReminderType.DUE_SOON);
        }

        @Test
        void aDueSoonStillPendingWhenTheDeadlinePassesIsSuppressed() {
            Task task = dueIn(Duration.ofHours(1), CREATOR, ASSIGNEE);
            world.scheduler.evaluate();
            world.clock.advance(Duration.ofHours(2));
            worker.drain();

            assertThat(deliveredFor(task)).noneMatch(d -> d.type() == ReminderType.DUE_SOON);
            ReminderIdentity dueSoon = world.store.findReminder(task.id(), ASSIGNEE, ReminderType.DUE_SOON,
                    task.deadline().dueAt()).orElseThrow();
            assertThat(dueSoon.outcome()).isEqualTo(RecipientOutcome.SUPPRESSED);
        }

        @Test
        void completionAndCancellationSuppressPendingReminders() {
            Task done = dueIn(Duration.ofHours(1), CREATOR, ASSIGNEE);
            Task cancelled = dueIn(Duration.ofHours(1), CREATOR, ASSIGNEE);
            world.scheduler.evaluate();
            world.complete(done.id());
            world.cancel(cancelled.id());
            worker.drain();
            world.clock.advance(Duration.ofHours(2));
            tick();

            assertThat(deliveredFor(done)).isEmpty();
            assertThat(deliveredFor(cancelled)).isEmpty();
        }

        @Test
        void undatedTasksAndRemovedDeadlinesGetNoReminders() {
            Task undated = world.task(CREATOR, ASSIGNEE, null);
            Task removed = dueIn(Duration.ofHours(1), CREATOR, ASSIGNEE);
            world.scheduler.evaluate();
            world.reschedule(removed.id(), null);
            worker.drain();
            world.clock.advance(Duration.ofDays(2));
            tick();

            assertThat(deliveredFor(undated)).isEmpty();
            assertThat(deliveredFor(removed)).isEmpty();
        }

        @Test
        void reschedulingSuppressesTheOldDeadlineAndSchedulesTheNewOne() {
            Task task = dueIn(Duration.ofHours(2), CREATOR, ASSIGNEE);
            Instant oldDue = task.deadline().dueAt();
            world.scheduler.evaluate();
            Instant newDue = world.now().plus(Duration.ofHours(5));
            world.reschedule(task.id(), newDue);
            tick();

            assertThat(deliveredFor(task)).extracting(Delivered::dueAt).containsExactly(newDue);
            assertThat(world.store.findReminder(task.id(), ASSIGNEE, ReminderType.DUE_SOON, oldDue)).get()
                    .extracting(ReminderIdentity::outcome).isEqualTo(RecipientOutcome.SUPPRESSED);
        }

        @Test
        void restoringADeadlineWhoseReminderWasDeliveredDoesNotRepeatIt() {
            Task task = dueIn(Duration.ofHours(2), CREATOR, ASSIGNEE);
            Instant original = task.deadline().dueAt();
            tick();
            world.reschedule(task.id(), world.now().plus(Duration.ofHours(10)));
            tick();
            world.reschedule(task.id(), original);
            tick();

            assertThat(deliveredFor(task)).filteredOn(d -> d.dueAt().equals(original)).hasSize(1);
            assertThat(world.store.findReminder(task.id(), ASSIGNEE, ReminderType.DUE_SOON, original)).get()
                    .extracting(ReminderIdentity::outcome).isEqualTo(RecipientOutcome.DELIVERED);
        }

        @Test
        void restoringADeadlineWhoseReminderWasSuppressedRequeuesItUnderTheSameIdentity() {
            Task task = dueIn(Duration.ofHours(2), CREATOR, ASSIGNEE);
            Instant original = task.deadline().dueAt();
            world.scheduler.evaluate();
            long firstEvent = world.store.findReminder(task.id(), ASSIGNEE, ReminderType.DUE_SOON, original)
                    .orElseThrow().eventId();
            world.reschedule(task.id(), world.now().plus(Duration.ofHours(30)));
            worker.drain();
            world.reschedule(task.id(), original);
            tick();

            ReminderIdentity identity = world.store.findReminder(task.id(), ASSIGNEE, ReminderType.DUE_SOON, original)
                    .orElseThrow();
            assertThat(identity.eventId()).isNotEqualTo(firstEvent);
            assertThat(identity.outcome()).isEqualTo(RecipientOutcome.DELIVERED);
            assertThat(deliveredFor(task)).extracting(Delivered::eventId).containsExactly(identity.eventId());
            assertThat(world.store.reminders).hasSize(1);
        }

        @Test
        void reopeningRequeuesAnOverdueReminderThatCompletionSuppressed() {
            Task task = dueIn(Duration.ofMinutes(-5), CREATOR, ASSIGNEE);
            world.scheduler.evaluate();
            world.complete(task.id());
            worker.drain();
            assertThat(deliveredFor(task)).isEmpty();

            world.reopen(task.id());
            tick();

            assertThat(deliveredFor(task)).extracting(Delivered::recipient).containsExactlyInAnyOrder(CREATOR, ASSIGNEE);
        }

        @Test
        void reopeningDoesNotRepeatADeliveredOverdueReminder() {
            Task task = dueIn(Duration.ofMinutes(-5), CREATOR, ASSIGNEE);
            tick();
            world.complete(task.id());
            world.reopen(task.id());
            tick();

            assertThat(deliveredFor(task)).hasSize(2);
        }

        @Test
        void aNewAssigneeHasADistinctReminderIdentity() {
            Task task = dueIn(Duration.ofHours(2), CREATOR, ASSIGNEE);
            tick();
            world.reassign(task.id(), REPLACEMENT);
            tick();

            assertThat(deliveredFor(task)).extracting(Delivered::recipient).containsExactly(ASSIGNEE, REPLACEMENT);
        }

        @Test
        void aReassignedReminderIsNotDeliveredToTheFormerAssignee() {
            Task task = dueIn(Duration.ofHours(2), CREATOR, ASSIGNEE);
            world.scheduler.evaluate();
            world.reassign(task.id(), REPLACEMENT);
            tick();

            assertThat(deliveredFor(task)).extracting(Delivered::recipient).containsExactly(REPLACEMENT);
        }

        @Test
        void inactiveRecipientsGetNoReminderIdentity() {
            Task task = world.task(CREATOR, INACTIVE, world.now().plus(Duration.ofHours(1)));
            tick();
            world.clock.advance(Duration.ofHours(2));
            tick();

            assertThat(deliveredFor(task)).extracting(Delivered::recipient).containsOnly(CREATOR);
            assertThat(world.store.reminders.keySet()).noneMatch(k -> k.recipient().equals(INACTIVE));
        }

        @Test
        void aLostAcknowledgmentIsRedeliveredButNotDuplicated() {
            Task task = dueIn(Duration.ofHours(2), CREATOR, ASSIGNEE);
            worker.failNewEventsWith(List.of(DeliveryFixtures.Fault.LOSE_ACK));
            tick();
            world.clock.advance(TaskOutboxService.LEASE);
            tick();

            assertThat(deliveredFor(task)).hasSize(1);
            OutboxRecord event = world.store.reminderEvents(task.id()).getFirst();
            assertThat(event.state()).isEqualTo(OutboxState.ACKNOWLEDGED);
            assertThat(event.attemptCount()).isEqualTo(2);
        }

        @Test
        void evaluationCreatesEventsAndIdentitiesTogether() {
            Task a = dueIn(Duration.ofHours(1), CREATOR, ASSIGNEE);
            Task b = dueIn(Duration.ofMinutes(-1), CREATOR, REPLACEMENT);

            List<Long> created = world.scheduler.evaluate();

            Set<Long> identityEvents = new HashSet<>();
            world.store.reminders.values().forEach(r -> identityEvents.add(r.eventId()));
            assertThat(created).containsExactlyInAnyOrderElementsOf(identityEvents);
            assertThat(world.store.reminderEvents(a.id())).hasSize(1);
            assertThat(world.store.reminderEvents(b.id())).hasSize(2);
            assertThat(world.scheduler.evaluate()).isEmpty();
        }
    }
}
