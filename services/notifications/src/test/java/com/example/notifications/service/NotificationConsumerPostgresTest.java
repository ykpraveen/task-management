package com.example.notifications.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.example.notifications.persistence.DeliveryWork;
import com.example.notifications.persistence.DeliveryWorkRepository;
import com.example.notifications.persistence.Notification;
import com.example.notifications.persistence.NotificationRepository;
import com.example.notifications.security.ActiveUserDirectory;
import com.example.notifications.service.EventRejectedException.Reason;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * Event consumption against real PostgreSQL (T081), set up as in Compose: the privileged
 * {@code bootstrap.sql}, the identity migrations, then this service's Flyway migrations as
 * {@code notification_owner}. Everything under test runs as the runtime role
 * {@code notification_app}.
 *
 * <p>Schema contract for the first notifications migration (T088), in schema {@code notification}:
 * {@code consumed_event} (unique {@code event_id}, payload hash, processing time) with retained
 * per-recipient outcomes; {@code notification} ({@code id, source_event_id, recipient_id, task_id,
 * type, created_at, read_at}, unique {@code (source_event_id, recipient_id)}); {@code delivery_work}
 * ({@code id, notification_id, channel, event_idempotency_key, state, available_at, lease_until,
 * claim_token, attempt_count, last_error, provider_receipt, policy_epoch, created_at, sent_at}, unique
 * {@code (notification_id, channel)}); {@code delivery_policy} ({@code channel, enabled, epoch,
 * updated_at}) with email disabled by default. Behavior contract: {@link NotificationConsumer},
 * {@link NotificationRepository}, {@link DeliveryWorkRepository}.
 */
@Testcontainers
class NotificationConsumerPostgresTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/database/bootstrap/bootstrap.sql"), "/bootstrap.sql");

    static final String OWNER_PASSWORD = "notification-owner-test";
    static final String APP_PASSWORD = "notification-app-test";
    static final Instant NOW = Instant.parse("2026-11-20T09:00:00Z");
    static final long TASK_ID = 9_007_199_254_740_993L;

    static JdbcTemplate admin;
    static JdbcTemplate app;
    static DataSourceTransactionManager appTransactions;
    static ExecutorService pool;

    static UUID creator;
    static UUID assignee;
    static UUID outsider;
    static UUID deactivated;

    final AtomicLong eventIds = new AtomicLong(9_007_199_254_740_000L);
    MutableClock clock;
    NotificationConsumer consumer;
    NotificationRepository notifications;
    DeliveryWorkRepository work;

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
                "-v", "notification_owner_password=" + OWNER_PASSWORD,
                "-v", "notification_app_password=" + APP_PASSWORD,
                "-f", "/bootstrap.sql");
        assertThat(bootstrap.getExitCode()).as("bootstrap.sql: %s", bootstrap.getStderr()).isZero();

        Flyway.configure()
                .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("filesystem:../../infra/identity/migrations")
                .schemas("identity").createSchemas(false).table("bootstrap_schema_history")
                .load().migrate();
        admin.update("insert into identity.settings (default_time_zone) values ('Europe/Berlin')");

        Flyway.configure()
                .dataSource(url, "notification_owner", OWNER_PASSWORD)
                .locations("filesystem:src/main/resources/db/migration")
                .schemas("notification").defaultSchema("notification").createSchemas(false)
                .table("flyway_schema_history")
                .outOfOrder(false)
                .load().migrate();

        DriverManagerDataSource appDataSource = new DriverManagerDataSource(url, "notification_app", APP_PASSWORD);
        app = new JdbcTemplate(appDataSource);
        appTransactions = new DataSourceTransactionManager(appDataSource);
        pool = Executors.newFixedThreadPool(8);

        creator = directoryUser("creator@demo.invalid");
        assignee = directoryUser("assignee@demo.invalid");
        outsider = directoryUser("outsider@demo.invalid");
        deactivated = directoryUser("deactivated@demo.invalid");
        admin.update("update auth.users set banned_until = now() + interval '1 day' where id = ?", deactivated);
        assertThat(admin.queryForObject("select active from identity.directory where user_id = ?", Boolean.class,
                deactivated)).isFalse();
    }

    @AfterAll
    static void shutdown() {
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    @BeforeEach
    void clean() {
        admin.execute("truncate notification.delivery_work, notification.notification, notification.consumed_event cascade");
        clock = new MutableClock(NOW);
        consumer = new NotificationConsumer(app, appTransactions, new ActiveUserDirectory(app), clock);
        notifications = new NotificationRepository(app);
        work = new DeliveryWorkRepository(app);
    }

    // ------------------------------------------------------------------ helpers

    TaskEvent assignment(UUID... recipients) {
        return new TaskEvent(eventIds.incrementAndGet(), 1, "task_assigned", TASK_ID, creator, NOW.minusSeconds(5),
                List.of(recipients), null);
    }

    TaskEvent overdue(UUID... recipients) {
        return new TaskEvent(eventIds.incrementAndGet(), 1, "overdue", TASK_ID, null, NOW.minusSeconds(5),
                List.of(recipients), new TaskEvent.Reminder("overdue", NOW.minus(Duration.ofMinutes(1))));
    }

    ConsumeResult consumeAll(TaskEvent event) {
        return consumer.consume(event, event.recipientIds());
    }

    List<Map<String, Object>> notificationRows() {
        return app.queryForList("select * from notification.notification order by id");
    }

    long count(String table) {
        return admin.queryForObject("select count(*) from notification." + table, Long.class);
    }

    List<DeliveryWork> workFor(long notificationId) {
        return work.forNotification(notificationId);
    }

    static UUID directoryUser(String email) {
        UUID id = UUID.randomUUID();
        admin.update("insert into auth.users (id, email, email_confirmed_at) values (?, ?, now())", id, email);
        assertThat(admin.queryForObject("select active from identity.directory where user_id = ?", Boolean.class, id))
                .isTrue();
        return id;
    }

    static void assertRejected(Runnable call, Reason reason) {
        EventRejectedException thrown = catchThrowableOfType(EventRejectedException.class, call::run);
        assertThat(thrown).as("expected %s", reason).isNotNull();
        assertThat(thrown.reason()).isEqualTo(reason);
    }

    // ------------------------------------------------------------------ deduplication

    @Nested
    class Deduplication {

        @Test
        void firstConsumptionCreatesOneInboxEntryAndItsDeliveryWorkPerRecipient() {
            TaskEvent event = assignment(assignee);

            ConsumeResult result = consumeAll(event);

            assertThat(result.replayed()).isFalse();
            assertThat(result.eventId()).isEqualTo(event.eventId());
            assertThat(result.outcomes()).containsExactlyEntriesOf(Map.of(assignee, RecipientOutcome.DELIVERED));
            assertThat(notificationRows()).singleElement().satisfies(row -> {
                assertThat(((Number) row.get("source_event_id")).longValue()).isEqualTo(event.eventId());
                assertThat(row).containsEntry("recipient_id", assignee).containsEntry("type", "task_assigned");
                assertThat(((Number) row.get("task_id")).longValue()).isEqualTo(TASK_ID);
                assertThat(row.get("read_at")).isNull();
            });
            long notificationId = ((Number) notificationRows().getFirst().get("id")).longValue();
            assertThat(workFor(notificationId)).singleElement().satisfies(w -> {
                assertThat(w.channel()).isEqualTo("realtime_hint");
                assertThat(w.state()).isEqualTo("pending");
                assertThat(w.attemptCount()).isZero();
                assertThat(w.idempotencyKey()).isNotBlank();
            });
            assertThat(count("consumed_event")).isEqualTo(1);
        }

        @Test
        void aRedeliveredEventReplaysTheStoredOutcomesAndWritesNothing() {
            TaskEvent event = assignment(assignee, creator);
            ConsumeResult first = consumer.consume(event, List.of(assignee));
            long rows = count("notification");
            long works = count("delivery_work");

            // A lost acknowledgment: the task API now resolves differently, but the stored outcome wins.
            clock.advance(Duration.ofMinutes(2));
            ConsumeResult again = consumer.consume(event, List.of(assignee, creator));

            assertThat(again.replayed()).isTrue();
            assertThat(again.outcomes()).isEqualTo(first.outcomes())
                    .containsExactlyInAnyOrderEntriesOf(Map.of(assignee, RecipientOutcome.DELIVERED,
                            creator, RecipientOutcome.SUPPRESSED));
            assertThat(count("notification")).isEqualTo(rows);
            assertThat(count("delivery_work")).isEqualTo(works);
            assertThat(count("consumed_event")).isEqualTo(1);
        }

        @Test
        void concurrentRedeliveriesCreateTheInboxEntryOnce() throws Exception {
            TaskEvent event = assignment(assignee);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ConsumeResult>> results = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return consumeAll(event);
                }));
            }
            start.countDown();

            Set<Map<UUID, RecipientOutcome>> outcomes = new HashSet<>();
            int fresh = 0;
            for (Future<ConsumeResult> result : results) {
                ConsumeResult r = result.get(30, TimeUnit.SECONDS);
                outcomes.add(r.outcomes());
                fresh += r.replayed() ? 0 : 1;
            }
            assertThat(fresh).isEqualTo(1);
            assertThat(outcomes).containsExactly(Map.of(assignee, RecipientOutcome.DELIVERED));
            assertThat(count("notification")).isEqualTo(1);
            assertThat(count("delivery_work")).isEqualTo(1);
        }
    }

    // ------------------------------------------------------------------ payload hashes and envelopes

    @Nested
    class PayloadHashes {

        static Stream<Arguments> changedPayloads() {
            return Stream.of(
                    Arguments.of("event type", (Changer) e -> new TaskEvent(e.eventId(), 1, "comment_added", e.taskId(),
                            e.actorId(), e.occurredAt(), e.recipientIds(), e.reminder())),
                    Arguments.of("task", (Changer) e -> new TaskEvent(e.eventId(), 1, e.eventType(), e.taskId() + 1,
                            e.actorId(), e.occurredAt(), e.recipientIds(), e.reminder())),
                    Arguments.of("time", (Changer) e -> new TaskEvent(e.eventId(), 1, e.eventType(), e.taskId(),
                            e.actorId(), e.occurredAt().plusMillis(1), e.recipientIds(), e.reminder())),
                    Arguments.of("recipients", (Changer) e -> new TaskEvent(e.eventId(), 1, e.eventType(), e.taskId(),
                            e.actorId(), e.occurredAt(), List.of(e.recipientIds().getFirst(), UUID.randomUUID()),
                            e.reminder())),
                    Arguments.of("actor", (Changer) e -> new TaskEvent(e.eventId(), 1, e.eventType(), e.taskId(),
                            UUID.randomUUID(), e.occurredAt(), e.recipientIds(), e.reminder())));
        }

        interface Changer {
            TaskEvent change(TaskEvent event);
        }

        @ParameterizedTest(name = "changed {0}")
        @MethodSource("changedPayloads")
        void theSameEventIdWithAnotherPayloadIsRejectedAndChangesNothing(String what, Changer changer) {
            TaskEvent event = assignment(assignee);
            consumeAll(event);
            String hash = admin.queryForObject("select payload_hash::text from notification.consumed_event where event_id = ?",
                    String.class, event.eventId());

            assertRejected(() -> consumeAll(changer.change(event)), Reason.PAYLOAD_CONFLICT);

            assertThat(count("notification")).isEqualTo(1);
            assertThat(count("delivery_work")).isEqualTo(1);
            assertThat(admin.queryForObject("select payload_hash::text from notification.consumed_event where event_id = ?",
                    String.class, event.eventId())).isEqualTo(hash);
        }

        @Test
        void theHashIsStableAcrossRecipientOrder() {
            TaskEvent event = assignment(assignee, creator);
            consumeAll(event);
            TaskEvent reordered = new TaskEvent(event.eventId(), 1, event.eventType(), event.taskId(), event.actorId(),
                    event.occurredAt(), List.of(creator, assignee), null);

            assertThat(consumeAll(reordered).replayed()).isTrue();
        }

        static Stream<Arguments> invalidEnvelopes() {
            Instant at = NOW;
            UUID someone = UUID.fromString("00000000-0000-4000-8000-000000000001");
            return Stream.of(
                    Arguments.of("schema version 2", new TaskEvent(1, 2, "task_assigned", TASK_ID, null, at, List.of(someone), null)),
                    Arguments.of("schema version 0", new TaskEvent(1, 0, "task_assigned", TASK_ID, null, at, List.of(someone), null)),
                    Arguments.of("event ID 0", new TaskEvent(0, 1, "task_assigned", TASK_ID, null, at, List.of(someone), null)),
                    Arguments.of("negative task ID", new TaskEvent(1, 1, "task_assigned", -1, null, at, List.of(someone), null)),
                    Arguments.of("event type with spaces", new TaskEvent(1, 1, "Task assigned", TASK_ID, null, at, List.of(someone), null)),
                    Arguments.of("event type with markup", new TaskEvent(1, 1, "<b>x</b>", TASK_ID, null, at, List.of(someone), null)),
                    Arguments.of("missing time", new TaskEvent(1, 1, "task_assigned", TASK_ID, null, null, List.of(someone), null)),
                    Arguments.of("missing recipients", new TaskEvent(1, 1, "task_assigned", TASK_ID, null, at, null, null)),
                    Arguments.of("17 recipients", new TaskEvent(1, 1, "task_assigned", TASK_ID, null, at,
                            IntStream.range(0, 17).mapToObj(i -> UUID.randomUUID()).toList(), null)),
                    Arguments.of("unknown reminder type", new TaskEvent(1, 1, "overdue", TASK_ID, null, at, List.of(someone),
                            new TaskEvent.Reminder("someday", at))));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("invalidEnvelopes")
        void invalidEnvelopesAreRejectedWithoutWritingAnything(String what, TaskEvent event) {
            assertRejected(() -> consumer.consume(event, event.recipientIds() == null ? List.of() : event.recipientIds()),
                    Reason.INVALID_ENVELOPE);

            assertThat(count("consumed_event")).isZero();
            assertThat(count("notification")).isZero();
            assertThat(count("delivery_work")).isZero();
        }
    }

    // ------------------------------------------------------------------ inbox uniqueness

    @Nested
    class InboxUniqueness {

        @Test
        void theDatabaseAllowsOneNotificationPerEventAndRecipient() {
            TaskEvent event = assignment(assignee);
            consumeAll(event);

            assertThatThrownBy(() -> app.update("""
                    insert into notification.notification (source_event_id, recipient_id, task_id, type, created_at)
                    values (?, ?, ?, 'task_assigned', now())
                    """, event.eventId(), assignee, TASK_ID)).isInstanceOf(DataIntegrityViolationException.class);
        }

        @Test
        void theDatabaseAllowsOneDeliveryWorkPerNotificationAndChannel() {
            consumeAll(assignment(assignee));
            long notificationId = ((Number) notificationRows().getFirst().get("id")).longValue();

            assertThatThrownBy(() -> app.update("""
                    insert into notification.delivery_work
                        (notification_id, channel, event_idempotency_key, state, available_at, policy_epoch)
                    values (?, 'realtime_hint', 'duplicate', 'pending', now(), 0)
                    """, notificationId)).isInstanceOf(DataIntegrityViolationException.class);
        }

        @Test
        void deliveryWorkChannelsAndStatesAreClosedSets() {
            consumeAll(assignment(assignee));
            long notificationId = ((Number) notificationRows().getFirst().get("id")).longValue();

            assertThatThrownBy(() -> app.update("""
                    insert into notification.delivery_work
                        (notification_id, channel, event_idempotency_key, state, available_at, policy_epoch)
                    values (?, 'sms', 'k1', 'pending', now(), 0)
                    """, notificationId)).isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> app.update("update notification.delivery_work set state = 'delivered'"))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }

        @Test
        void inboxRowsHaveNoColumnForTaskText() {
            List<String> columns = admin.queryForList("""
                    select column_name from information_schema.columns
                    where table_schema = 'notification' and table_name = 'notification'
                    """, String.class);
            assertThat(columns).containsExactlyInAnyOrder("id", "source_event_id", "recipient_id", "task_id", "type",
                    "created_at", "read_at");
        }

        @Test
        void eachRecipientGetsTheirOwnEntry() {
            TaskEvent event = overdue(creator, assignee);
            consumeAll(event);

            assertThat(notificationRows()).extracting(row -> row.get("recipient_id"))
                    .containsExactlyInAnyOrder(creator, assignee);
            assertThat(notificationRows()).extracting(row -> row.get("type")).containsOnly("overdue");
        }
    }

    // ------------------------------------------------------------------ recipient authorization

    @Nested
    class RecipientAuthorization {

        @Test
        void recipientsTheTaskApiDidNotResolveAreSuppressed() {
            TaskEvent event = overdue(creator, assignee);

            ConsumeResult result = consumer.consume(event, List.of(creator));

            assertThat(result.outcomes()).containsExactlyInAnyOrderEntriesOf(Map.of(
                    creator, RecipientOutcome.DELIVERED, assignee, RecipientOutcome.SUPPRESSED));
            assertThat(notificationRows()).extracting(row -> row.get("recipient_id")).containsExactly(creator);
        }

        @Test
        void resolvedUsersOutsideTheOriginalCandidatesAreNeverAdded() {
            TaskEvent event = assignment(assignee);

            ConsumeResult result = consumer.consume(event, List.of(assignee, outsider));

            assertThat(result.outcomes()).containsOnlyKeys(assignee);
            assertThat(notificationRows()).extracting(row -> row.get("recipient_id")).containsExactly(assignee);
        }

        @Test
        void theActorIsNeverNotifiedOfTheirOwnAction() {
            TaskEvent event = assignment(assignee, creator);

            ConsumeResult result = consumeAll(event);

            assertThat(result.outcomes()).containsEntry(creator, RecipientOutcome.SUPPRESSED)
                    .containsEntry(assignee, RecipientOutcome.DELIVERED);
            assertThat(notificationRows()).extracting(row -> row.get("recipient_id")).containsExactly(assignee);
        }

        @Test
        void inactiveRecipientsAreSuppressed() {
            TaskEvent event = overdue(creator, deactivated);

            ConsumeResult result = consumeAll(event);

            assertThat(result.outcomes()).containsEntry(deactivated, RecipientOutcome.SUPPRESSED)
                    .containsEntry(creator, RecipientOutcome.DELIVERED);
            assertThat(notificationRows()).extracting(row -> row.get("recipient_id")).containsExactly(creator);
        }

        @Test
        void anEventWithNoDeliveredRecipientIsStillRecordedAsConsumed() {
            TaskEvent event = assignment(assignee);

            ConsumeResult result = consumer.consume(event, List.of());

            assertThat(result.outcomes()).containsExactlyEntriesOf(Map.of(assignee, RecipientOutcome.SUPPRESSED));
            assertThat(count("notification")).isZero();
            assertThat(count("consumed_event")).isEqualTo(1);
            assertThat(consumer.consume(event, List.of(assignee)).replayed()).isTrue();
            assertThat(count("notification")).isZero();
        }

        @Test
        void theRuntimeRoleHasNoAccessToTheTaskSchema() {
            assertThat(admin.queryForObject("select has_schema_privilege('notification_app', 'task', 'USAGE')",
                    Boolean.class)).isFalse();
        }
    }

    // ------------------------------------------------------------------ read state

    @Nested
    class ReadState {

        long deliveredTo(UUID recipient) {
            consumer.consume(assignment(recipient), List.of(recipient));
            return notifications.inbox(recipient, 1).getFirst().id();
        }

        @Test
        void newNotificationsAreUnreadAndCounted() {
            deliveredTo(assignee);
            deliveredTo(assignee);

            assertThat(notifications.inbox(assignee, 10)).hasSize(2).allSatisfy(n -> assertThat(n.readAt()).isNull());
            assertThat(notifications.unreadCount(assignee)).isEqualTo(2);
        }

        @Test
        void markingReadKeepsTheFirstReadTimeAndUpdatesTheCount() {
            long id = deliveredTo(assignee);
            deliveredTo(assignee);
            Instant firstRead = NOW.plusSeconds(60);

            assertThat(notifications.markRead(assignee, id, firstRead)).isTrue();
            assertThat(notifications.markRead(assignee, id, firstRead.plusSeconds(60))).isTrue();

            Notification read = notifications.inbox(assignee, 10).stream().filter(n -> n.id() == id).findFirst().orElseThrow();
            assertThat(read.readAt()).isEqualTo(firstRead.truncatedTo(ChronoUnit.MICROS));
            assertThat(notifications.unreadCount(assignee)).isEqualTo(1);
        }

        @Test
        void nobodyCanReadOrMarkAnotherRecipientsNotification() {
            long id = deliveredTo(assignee);

            assertThat(notifications.markRead(creator, id, NOW)).isFalse();
            assertThat(notifications.inbox(creator, 10)).isEmpty();
            assertThat(notifications.unreadCount(creator)).isZero();
            assertThat(notifications.inbox(assignee, 10).getFirst().readAt()).isNull();
        }

        @Test
        void theInboxIsNewestFirstAndBounded() {
            List<Long> ids = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                clock.advance(Duration.ofSeconds(1));
                ids.add(deliveredTo(assignee));
            }

            assertThat(notifications.inbox(assignee, 3)).extracting(Notification::id)
                    .containsExactly(ids.get(4), ids.get(3), ids.get(2));
        }
    }

    // ------------------------------------------------------------------ delivery-work recovery

    @Nested
    class DeliveryWorkRecovery {

        @Test
        void workCommittedBeforeACrashIsStillClaimableAndNotDuplicatedByRedelivery() {
            TaskEvent event = assignment(assignee);
            consumeAll(event);
            // Crash before the source acknowledgment: the task API redelivers the same event.
            consumeAll(event);

            List<DeliveryWork> claimed = work.claim(NOW, Duration.ofSeconds(60), 100);
            assertThat(claimed).singleElement().satisfies(w -> {
                assertThat(w.channel()).isEqualTo("realtime_hint");
                assertThat(w.state()).isEqualTo("leased");
                assertThat(w.claimToken()).isNotBlank();
                assertThat(w.attemptCount()).isEqualTo(1);
            });
        }

        @Test
        void anAbandonedLeaseIsReclaimedWithANewTokenAndFencesTheOldOne() {
            consumeAll(assignment(assignee));
            DeliveryWork first = work.claim(NOW, Duration.ofSeconds(60), 100).getFirst();
            assertThat(work.claim(NOW.plusSeconds(59), Duration.ofSeconds(60), 100)).isEmpty();

            DeliveryWork second = work.claim(NOW.plusSeconds(60), Duration.ofSeconds(60), 100).getFirst();

            assertThat(second.id()).isEqualTo(first.id());
            assertThat(second.claimToken()).isNotEqualTo(first.claimToken());
            assertThat(second.attemptCount()).isEqualTo(2);
            assertThat(work.markSent(first.id(), first.claimToken(), NOW.plusSeconds(61))).isFalse();
            assertThat(work.markSent(second.id(), second.claimToken(), NOW.plusSeconds(61))).isTrue();
            assertThat(work.forNotification(second.notificationId())).singleElement()
                    .extracting(DeliveryWork::state).isEqualTo("sent");
            assertThat(work.claim(NOW.plusSeconds(600), Duration.ofSeconds(60), 100)).isEmpty();
        }

        @Test
        void anExpiredLeaseCannotCompleteEvenIfNobodyReclaimedIt() {
            consumeAll(assignment(assignee));
            DeliveryWork leased = work.claim(NOW, Duration.ofSeconds(60), 100).getFirst();

            assertThat(work.markSent(leased.id(), leased.claimToken(), NOW.plusSeconds(60))).isFalse();
        }

        @Test
        void concurrentClaimsNeverShareWork() throws Exception {
            for (int i = 0; i < 40; i++) {
                consumeAll(assignment(assignee));
            }
            CountDownLatch start = new CountDownLatch(1);
            List<Callable<List<DeliveryWork>>> claims = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                claims.add(() -> {
                    start.await();
                    return work.claim(NOW, Duration.ofSeconds(60), 15);
                });
            }
            List<Future<List<DeliveryWork>>> futures = claims.stream().map(pool::submit).toList();
            start.countDown();

            List<Long> ids = new ArrayList<>();
            for (Future<List<DeliveryWork>> future : futures) {
                future.get(30, TimeUnit.SECONDS).forEach(w -> ids.add(w.id()));
            }
            assertThat(ids).doesNotHaveDuplicates().hasSize(40);
        }

        @Test
        void aFailedConsumptionLeavesNoPartialInboxOrWork() {
            admin.execute("""
                    create function notification.fail_delivery_work() returns trigger language plpgsql as
                    $$ begin raise exception 'simulated failure'; end $$;
                    create trigger fail_delivery_work before insert on notification.delivery_work
                        for each row execute function notification.fail_delivery_work();
                    """);
            try {
                TaskEvent event = assignment(assignee);
                assertThatThrownBy(() -> consumeAll(event)).isNotNull();

                assertThat(count("consumed_event")).isZero();
                assertThat(count("notification")).isZero();
                assertThat(count("delivery_work")).isZero();
            } finally {
                admin.execute("""
                        drop trigger fail_delivery_work on notification.delivery_work;
                        drop function notification.fail_delivery_work();
                        """);
            }
            TaskEvent retried = assignment(assignee);
            assertThat(consumeAll(retried).outcomes()).containsEntry(assignee, RecipientOutcome.DELIVERED);
        }

        @Test
        void emailIsDisabledByDefaultSoNoEmailWorkIsCreated() {
            assertThat(admin.queryForObject("select enabled from notification.delivery_policy where channel = 'email'",
                    Boolean.class)).isFalse();

            consumeAll(assignment(assignee));

            long notificationId = ((Number) notificationRows().getFirst().get("id")).longValue();
            assertThat(workFor(notificationId)).extracting(DeliveryWork::channel).containsExactly("realtime_hint");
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
