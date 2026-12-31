package com.example.notifications.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.notifications.persistence.DeliveryOutcome;
import com.example.notifications.persistence.DeliveryPolicyRepository;
import com.example.notifications.persistence.DeliveryWork;
import com.example.notifications.persistence.DeliveryWorkRepository;
import com.example.notifications.persistence.DeliveryWorkRepository.ReplayRefusal;
import com.example.notifications.security.ActiveUserDirectory;
import com.example.notifications.service.NotificationConsumer;
import com.example.notifications.service.RecipientOutcome;
import com.example.notifications.service.TaskEvent;
import com.example.notifications.taskapi.ClaimedEvent;
import com.example.notifications.taskapi.ResolvedEvent;
import com.example.notifications.taskapi.TaskApiClient;
import com.example.notifications.taskapi.TaskApiUnavailableException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * The delivery worker (T093) against real PostgreSQL with a scripted task API: consume before
 * acknowledge, replayed outcomes after a lost acknowledgment, visible failures for invalid events,
 * fenced delivery outcomes with bounded backoff, failure retention after ten attempts, and the
 * operator's explicit safe replay. Runs as the runtime role {@code notification_app}.
 */
@Testcontainers
class NotificationWorkerPostgresTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/database/bootstrap/bootstrap.sql"), "/bootstrap.sql");

    static final Instant NOW = Instant.parse("2026-11-20T09:00:00Z");
    static final long TASK_ID = 9_007_199_254_740_993L;

    static JdbcTemplate admin;
    static JdbcTemplate app;
    static DataSourceTransactionManager transactions;
    static UUID creator;
    static UUID assignee;

    final AtomicLong eventIds = new AtomicLong(9_007_199_254_750_000L);
    MutableClock clock;
    ScriptedTaskApi taskApi;
    DeliveryWorkRepository work;
    NotificationConsumer consumer;

    @BeforeAll
    static void migrate() throws Exception {
        String url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "stringtype=unspecified";
        admin = new JdbcTemplate(new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
        admin.execute(Files.readString(Path.of("src/test/resources/db/supabase-stub.sql")));
        ExecResult bootstrap = POSTGRES.execInContainer("psql", "-q", "-v", "ON_ERROR_STOP=1",
                "-U", POSTGRES.getUsername(), "-d", POSTGRES.getDatabaseName(),
                "-v", "identity_owner_password=identity-owner-test",
                "-v", "task_owner_password=task-owner-test",
                "-v", "task_app_password=task-app-test",
                "-v", "notification_owner_password=owner-test",
                "-v", "notification_app_password=app-test",
                "-f", "/bootstrap.sql");
        assertThat(bootstrap.getExitCode()).as("bootstrap.sql: %s", bootstrap.getStderr()).isZero();
        Flyway.configure().dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("filesystem:../../infra/identity/migrations")
                .schemas("identity").createSchemas(false).table("bootstrap_schema_history").load().migrate();
        admin.update("insert into identity.settings (default_time_zone) values ('Europe/Berlin')");
        Flyway.configure().dataSource(url, "notification_owner", "owner-test")
                .locations("filesystem:src/main/resources/db/migration")
                .schemas("notification").defaultSchema("notification").createSchemas(false)
                .table("flyway_schema_history").load().migrate();
        DriverManagerDataSource appDataSource = new DriverManagerDataSource(url, "notification_app", "app-test");
        app = new JdbcTemplate(appDataSource);
        transactions = new DataSourceTransactionManager(appDataSource);
        creator = directoryUser("creator@demo.invalid");
        assignee = directoryUser("assignee@demo.invalid");
    }

    @BeforeEach
    void clean() {
        admin.execute("""
                truncate notification.delivery_replay, notification.delivery_work, notification.notification,
                    notification.consumed_event cascade
                """);
        clock = new MutableClock(NOW);
        taskApi = new ScriptedTaskApi();
        work = new DeliveryWorkRepository(app);
        consumer = new NotificationConsumer(app, transactions, new ActiveUserDirectory(app), clock);
    }

    NotificationWorker worker(DeliveryChannelHandler... handlers) {
        return new NotificationWorker(taskApi, consumer, work, List.of(handlers), clock, "worker-test");
    }

    TaskEvent assignment() {
        return new TaskEvent(eventIds.incrementAndGet(), 1, "task_assigned", TASK_ID, creator, NOW.minusSeconds(5),
                List.of(assignee), null);
    }

    long count(String table) {
        return admin.queryForObject("select count(*) from notification." + table, Long.class);
    }

    Map<String, Object> workRow() {
        return admin.queryForMap("select * from notification.delivery_work where channel = 'realtime_hint'");
    }

    static UUID directoryUser(String email) {
        UUID id = UUID.randomUUID();
        admin.update("insert into auth.users (id, email, email_confirmed_at) values (?, ?, now())", id, email);
        return id;
    }

    // ------------------------------------------------------------------ source events

    @Nested
    class SourceEvents {

        @Test
        void consumesBeforeAcknowledgingEveryOriginalRecipient() {
            TaskEvent event = assignment();
            taskApi.claims.add(List.of(new ClaimedEvent(event, "token-1", NOW.plusSeconds(60))));

            assertThat(worker().pollSourceEvents()).isEqualTo(1);

            assertThat(taskApi.calls).containsExactly("claim", "resolve " + event.eventId(), "ack " + event.eventId());
            assertThat(taskApi.acks).containsExactly(Map.of(assignee, RecipientOutcome.DELIVERED));
            assertThat(count("notification")).isEqualTo(1);
            assertThat(count("delivery_work")).isEqualTo(1);
        }

        @Test
        void aLostAcknowledgmentIsRedeliveredAndReplaysTheSameOutcomeOnce() {
            TaskEvent event = assignment();
            ClaimedEvent claimed = new ClaimedEvent(event, "token-1", NOW.plusSeconds(60));
            taskApi.claims.add(List.of(claimed));
            taskApi.ackFails = true;
            assertThat(worker().pollSourceEvents()).isZero();

            // Redelivered after the lease; the task API would now resolve nobody, but the stored outcome wins.
            taskApi.ackFails = false;
            taskApi.resolveWith = e -> List.of();
            taskApi.claims.add(List.of(new ClaimedEvent(event, "token-2", NOW.plusSeconds(120))));
            assertThat(worker().pollSourceEvents()).isEqualTo(1);

            assertThat(taskApi.acks).containsExactly(Map.of(assignee, RecipientOutcome.DELIVERED));
            assertThat(count("notification")).isEqualTo(1);
            assertThat(count("delivery_work")).isEqualTo(1);
        }

        @Test
        void anInvalidEnvelopeIsReportedNotAcknowledged() {
            TaskEvent invalid = new TaskEvent(eventIds.incrementAndGet(), 2, "task_assigned", TASK_ID, creator, NOW,
                    List.of(assignee), null);
            taskApi.claims.add(List.of(new ClaimedEvent(invalid, "token-1", NOW.plusSeconds(60))));

            assertThat(worker().pollSourceEvents()).isZero();

            assertThat(taskApi.calls).contains("retry " + invalid.eventId() + " invalid_envelope")
                    .noneMatch(call -> call.startsWith("ack"));
            assertThat(count("consumed_event")).isZero();
        }

        @Test
        void aTaskApiOutageLeavesTheEventForRedelivery() {
            taskApi.claimFails = true;

            assertThat(worker().pollSourceEvents()).isZero();
            assertThat(count("consumed_event")).isZero();
        }
    }

    // ------------------------------------------------------------------ delivery work

    @Nested
    class DeliveryWorkOutcomes {

        final List<DeliveryWork> seen = new ArrayList<>();
        Function<DeliveryWork, DeliveryOutcome> answer = w -> new DeliveryOutcome.Sent("ok");

        DeliveryChannelHandler realtime() {
            return new DeliveryChannelHandler() {
                @Override
                public String channel() {
                    return "realtime_hint";
                }

                @Override
                public DeliveryOutcome deliver(DeliveryWork w) {
                    seen.add(w);
                    return answer.apply(w);
                }
            };
        }

        @Test
        void sentWorkIsCompletedAndNotLeasedAgain() {
            consumer.consume(assignment(), List.of(assignee));

            assertThat(worker(realtime()).deliverPendingWork()).isEqualTo(1);

            assertThat(workRow()).containsEntry("state", "sent").containsEntry("provider_receipt", "ok");
            clock.advance(Duration.ofHours(1));
            assertThat(worker(realtime()).deliverPendingWork()).isZero();
        }

        @Test
        void workWithoutAHandlerStaysDurablyPending() {
            consumer.consume(assignment(), List.of(assignee));

            assertThat(worker().deliverPendingWork()).isZero();

            assertThat(workRow()).containsEntry("state", "pending").containsEntry("attempt_count", 0);
        }

        @Test
        void retriesBackOffAndAreRetainedAsFailedAfterTenAttempts() {
            consumer.consume(assignment(), List.of(assignee));
            answer = w -> new DeliveryOutcome.Retry(clock.instant().plus(
                    com.example.notifications.delivery.Backoff.after(w.attemptCount())), "gateway_unavailable");
            NotificationWorker worker = worker(realtime());

            worker.deliverPendingWork();
            assertThat(workRow()).containsEntry("state", "pending").containsEntry("attempt_count", 1)
                    .containsEntry("last_error", "gateway_unavailable");
            assertThat(worker.deliverPendingWork()).as("not before the backoff").isZero();

            for (int attempt = 2; attempt <= DeliveryWorkRepository.MAX_ATTEMPTS; attempt++) {
                clock.advance(Duration.ofSeconds(61));
                assertThat(worker.deliverPendingWork()).isEqualTo(1);
            }

            assertThat(workRow()).containsEntry("state", "failed").containsEntry("attempt_count", 10)
                    .containsEntry("last_error", "gateway_unavailable");
            clock.advance(Duration.ofHours(1));
            assertThat(worker.deliverPendingWork()).isZero();
            assertThat(seen).hasSize(10);
        }

        @Test
        void aLeaseAbandonedOnTheLastAttemptIsRetainedAsFailed() {
            consumer.consume(assignment(), List.of(assignee));
            admin.update("update notification.delivery_work set attempt_count = 9");
            assertThat(work.claim(NOW, Duration.ofSeconds(60), 10)).hasSize(1);

            clock.advance(Duration.ofSeconds(61));
            assertThat(worker(realtime()).deliverPendingWork()).isZero();

            assertThat(workRow()).containsEntry("state", "failed").containsEntry("last_error", "lease_expired");
        }

        @Test
        void suppressedAndUnknownOutcomesAreTerminal() {
            consumer.consume(assignment(), List.of(assignee));
            answer = w -> new DeliveryOutcome.Unknown("gateway_timeout");

            worker(realtime()).deliverPendingWork();

            assertThat(workRow()).containsEntry("state", "unknown").containsEntry("last_error", "gateway_timeout");
            clock.advance(Duration.ofHours(1));
            assertThat(worker(realtime()).deliverPendingWork()).isZero();
        }

        @Test
        void aThrowingHandlerIsRetriedNotLost() {
            consumer.consume(assignment(), List.of(assignee));
            answer = w -> {
                throw new IllegalStateException("boom");
            };

            worker(realtime()).deliverPendingWork();

            assertThat(workRow()).containsEntry("state", "pending").containsEntry("last_error", "handler_failure");
        }
    }

    // ------------------------------------------------------------------ operator replay

    @Nested
    class Replay {

        long failedWork(String channel, String state) {
            consumer.consume(assignment(), List.of(assignee));
            long id = admin.queryForObject("select id from notification.delivery_work", Long.class);
            admin.update("update notification.delivery_work set channel = ?, state = ?, attempt_count = 10, last_error = 'gateway_unavailable' where id = ?",
                    channel, state, id);
            return id;
        }

        @Test
        void requeuesFailedWorkWithAFreshBudgetAndRecordsWhoAndWhen() {
            long id = failedWork("realtime_hint", "failed");

            assertThat(work.replay(id, "ops@demo.invalid", NOW.plusSeconds(5))).isEmpty();

            assertThat(work.find(id)).get().satisfies(w -> {
                assertThat(w.state()).isEqualTo("pending");
                assertThat(w.attemptCount()).isZero();
            });
            assertThat(admin.queryForMap("select * from notification.delivery_replay where work_id = ?", id))
                    .containsEntry("previous_state", "failed")
                    .containsEntry("previous_error", "gateway_unavailable")
                    .containsEntry("replayed_by", "ops@demo.invalid");
        }

        @Test
        void allowsUnknownRealtimeHintsBecauseDuplicatesAreHarmless() {
            long id = failedWork("realtime_hint", "unknown");

            assertThat(work.replay(id, "ops", NOW)).isEmpty();
        }

        @Test
        void refusesUnknownEmailAndNonFailedWork() {
            long unknownEmail = failedWork("email", "unknown");
            assertThat(work.replay(unknownEmail, "ops", NOW)).contains(ReplayRefusal.AMBIGUOUS_EMAIL);

            admin.update("update notification.delivery_work set state = 'pending', channel = 'realtime_hint'");
            assertThat(work.replay(unknownEmail, "ops", NOW)).contains(ReplayRefusal.NOT_REPLAYABLE);
            assertThat(work.replay(Long.MAX_VALUE, "ops", NOW)).contains(ReplayRefusal.NOT_FOUND);
            assertThat(count("delivery_replay")).isZero();
        }

        @Test
        void theRuntimeRoleCannotRewriteTheReplayAudit() {
            long id = failedWork("realtime_hint", "failed");
            work.replay(id, "ops", NOW);

            assertThat(admin.queryForObject("select has_table_privilege('notification_app', 'notification.delivery_replay', 'UPDATE')",
                    Boolean.class)).isFalse();
            assertThat(admin.queryForObject("select has_table_privilege('notification_app', 'notification.delivery_replay', 'DELETE')",
                    Boolean.class)).isFalse();
        }
    }

    // ------------------------------------------------------------------ email policy (T100)

    /**
     * Operator policy changes run as the runtime role. Each test first forces a known state and
     * then compares epochs, so the shared policy row can be left in any state by another test.
     * Times are real (not NOW), because the migration opened the first interval at real now().
     */
    @Nested
    class EmailPolicy {

        DeliveryPolicyRepository policies;
        Instant at;

        @BeforeEach
        void start() {
            policies = new DeliveryPolicyRepository(app, transactions);
            // PostgreSQL keeps microseconds; Linux clocks give nanoseconds.
            at = Instant.now().plusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            policies.change(DeliveryPolicyRepository.EMAIL, false, "reset", at);
        }

        long epoch() {
            return admin.queryForObject("select epoch from notification.delivery_policy where channel = 'email'", Long.class);
        }

        @Test
        void enablingAdvancesTheEpochAndRecordsWhoAndWhen() {
            long before = epoch();
            Instant enableAt = at.plusSeconds(10);
            var state = policies.change(DeliveryPolicyRepository.EMAIL, true, "ops@demo.invalid", enableAt).orElseThrow();

            assertThat(state.changed()).isTrue();
            assertThat(state.epoch()).isEqualTo(before + 1);
            Map<String, Object> row = admin.queryForMap("select * from notification.delivery_policy where channel = 'email'");
            assertThat(row).containsEntry("enabled", true).containsEntry("updated_by", "ops@demo.invalid");
            assertThat(((java.sql.Timestamp) row.get("updated_at")).toInstant()).isEqualTo(enableAt);
            Map<String, Object> open = admin.queryForMap(
                    "select * from notification.delivery_policy_history where channel = 'email' and valid_to is null");
            assertThat(open).containsEntry("epoch", before + 1).containsEntry("enabled", true)
                    .containsEntry("changed_by", "ops@demo.invalid");
            Map<String, Object> closed = admin.queryForMap(
                    "select * from notification.delivery_policy_history where channel = 'email' and epoch = ?", before);
            assertThat(((java.sql.Timestamp) closed.get("valid_to")).toInstant()).isEqualTo(enableAt);
        }

        @Test
        void repeatingTheCurrentStateChangesNothing() {
            long before = epoch();
            Map<String, Object> rowBefore = admin.queryForMap("select * from notification.delivery_policy where channel = 'email'");
            long historyBefore = count("delivery_policy_history");
            var state = policies.change(DeliveryPolicyRepository.EMAIL, false, "someone-else", at.plusSeconds(5)).orElseThrow();

            assertThat(state.changed()).isFalse();
            assertThat(state.epoch()).isEqualTo(before);
            assertThat(admin.queryForMap("select * from notification.delivery_policy where channel = 'email'"))
                    .isEqualTo(rowBefore);
            assertThat(count("delivery_policy_history")).isEqualTo(historyBefore);
        }

        @Test
        void onlyEventsInsideTheEnabledEpochGetEmailAndDisablingSuppressesPendingEmail() {
            Instant enableAt = at.plusSeconds(10);
            policies.change(DeliveryPolicyRepository.EMAIL, true, "ops", enableAt);
            TaskEvent before = new TaskEvent(eventIds.incrementAndGet(), 1, "task_assigned", TASK_ID, creator,
                    enableAt.minusSeconds(1), List.of(assignee), null);
            TaskEvent inside = new TaskEvent(eventIds.incrementAndGet(), 1, "task_assigned", TASK_ID, creator,
                    enableAt.plusSeconds(1), List.of(assignee), null);
            consumer.consume(before, List.of(assignee));
            consumer.consume(inside, List.of(assignee));
            assertThat(admin.queryForObject("select count(*) from notification.delivery_work where channel = 'email'",
                    Long.class)).as("only the event inside the enabled epoch").isEqualTo(1);

            var disabled = policies.change(DeliveryPolicyRepository.EMAIL, false, "ops", enableAt.plusSeconds(20)).orElseThrow();

            assertThat(disabled.suppressedPending()).isEqualTo(1);
            assertThat(admin.queryForMap("select state, last_error from notification.delivery_work where channel = 'email'"))
                    .containsEntry("state", "suppressed").containsEntry("last_error", "policy_disabled");
            assertThat(admin.queryForList("select state from notification.delivery_work where channel = 'realtime_hint'",
                    String.class)).as("in-app hints are untouched").containsOnly("pending");
        }

        @Test
        void reEnablingNeverRevivesSuppressedOrOldEpochWork() {
            Instant enableAt = at.plusSeconds(10);
            policies.change(DeliveryPolicyRepository.EMAIL, true, "ops", enableAt);
            consumer.consume(new TaskEvent(eventIds.incrementAndGet(), 1, "task_assigned", TASK_ID, creator,
                    enableAt.plusSeconds(1), List.of(assignee), null), List.of(assignee));
            policies.change(DeliveryPolicyRepository.EMAIL, false, "ops", enableAt.plusSeconds(20));
            policies.change(DeliveryPolicyRepository.EMAIL, true, "ops", enableAt.plusSeconds(30));

            assertThat(admin.queryForList("select state from notification.delivery_work where channel = 'email'",
                    String.class)).containsExactly("suppressed");
        }
    }

    // ------------------------------------------------------------------ fakes

    /** Answers from queued claims; records every call. */
    static final class ScriptedTaskApi extends TaskApiClient {

        final List<List<ClaimedEvent>> claims = new ArrayList<>();
        final List<String> calls = new ArrayList<>();
        final List<Map<UUID, RecipientOutcome>> acks = new ArrayList<>();
        Function<TaskEvent, List<UUID>> resolveWith = TaskEvent::recipientIds;
        boolean claimFails;
        boolean ackFails;
        private final Map<Long, TaskEvent> events = new java.util.HashMap<>();

        ScriptedTaskApi() {
            super(null);
        }

        @Override
        public List<ClaimedEvent> claim(String workerId, int batchSize) {
            calls.add("claim");
            if (claimFails) {
                throw new TaskApiUnavailableException("outbox claim", null);
            }
            List<ClaimedEvent> next = claims.isEmpty() ? List.of() : claims.removeFirst();
            next.forEach(c -> events.put(c.event().eventId(), c.event()));
            return next;
        }

        @Override
        public ResolvedEvent resolve(long eventId, String claimToken) {
            calls.add("resolve " + eventId);
            TaskEvent event = events.get(eventId);
            List<UUID> applicable = resolveWith.apply(event);
            return new ResolvedEvent(eventId, applicable,
                    event.recipientIds().stream().filter(r -> !applicable.contains(r)).toList());
        }

        @Override
        public void acknowledge(long eventId, String claimToken, Map<UUID, RecipientOutcome> outcomes) {
            calls.add("ack " + eventId);
            if (ackFails) {
                throw new TaskApiUnavailableException("outbox ack", null);
            }
            acks.add(Map.copyOf(outcomes));
        }

        @Override
        public void retry(long eventId, String claimToken, String failureCode) {
            calls.add("retry " + eventId + " " + failureCode);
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
}
