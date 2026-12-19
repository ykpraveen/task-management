package com.example.notifications.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.notifications.security.ActiveUserDirectory;
import com.example.notifications.service.ConsumeResult;
import com.example.notifications.service.NotificationConsumer;
import com.example.notifications.service.RecipientOutcome;
import com.example.notifications.service.TaskEvent;
import com.example.notifications.taskapi.AccessCheck;
import com.example.notifications.taskapi.ClaimedEvent;
import com.example.notifications.taskapi.ResolvedEvent;
import com.example.notifications.taskapi.StaleClaimException;
import com.example.notifications.taskapi.TaskApiClient;
import com.example.notifications.taskapi.TaskApiUnavailableException;
import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * The notification service in a full Spring context (T083) against real PostgreSQL, set up as in
 * Compose (bootstrap, identity migrations, notification migrations as {@code notification_owner};
 * the app connects as {@code notification_app}), with a fake task API on a real local HTTP port so
 * credentials, wire formats and the five-second deadlines are exercised for real. Only user-token
 * signature validation is stubbed: {@code Bearer user.<uuid>} is accepted, and the active check
 * reads the real identity directory.
 *
 * <p>Covers contracts/http-api.md "Notifications API" (current-access filtering through bounded
 * task-owned authorization batches, failing closed with 503) and the notification side of
 * "Internal task API" (claim, ack, retry and resolve; stale claims; five-second timeouts; no
 * automatic retry of unsafe POSTs; failures visible as problems or typed exceptions that leak no
 * credentials). The wire format is documented on {@link TaskApiClient}.
 */
@SpringBootTest(properties = {
        "management.server.port=",
        "internal.callers.operator.token=operator-token-0123456789",
        "internal.callers.operator.scopes=operator"})
@AutoConfigureMockMvc
class NotificationIntegrationTest {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/database/bootstrap/bootstrap.sql"), "/bootstrap.sql");

    static final String OWNER_PASSWORD = "notification-owner-test";
    static final String APP_PASSWORD = "notification-app-test";
    static final String TASK_API_TOKEN = "task-api-token-for-notifications-0123456789";
    static final String JDBC_URL;
    static final JdbcTemplate ADMIN;
    static final FakeTaskApi TASK_API = FakeTaskApi.start();

    static {
        POSTGRES.start();
        JDBC_URL = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "stringtype=unspecified";
        ADMIN = new JdbcTemplate(new DriverManagerDataSource(JDBC_URL, POSTGRES.getUsername(), POSTGRES.getPassword()));
        migrate();
    }

    static final UUID CREATOR = directoryUser("creator@demo.invalid");
    static final UUID ASSIGNEE = directoryUser("assignee@demo.invalid");
    static final UUID OUTSIDER = directoryUser("outsider@demo.invalid");

    /** Above 2^53, so any numeric conversion on the way would change them. */
    static final long TASK_A = 9_007_199_254_740_993L;
    static final long TASK_B = 9_007_199_254_740_995L;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> JDBC_URL);
        registry.add("spring.datasource.username", () -> "notification_app");
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
        registry.add("task-api.internal-url", () -> TASK_API.baseUrl() + "/internal/v1");
        registry.add("task-api.token", () -> TASK_API_TOKEN);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    @Qualifier("taskApiClient")
    RestClient taskApiRestClient;

    @MockitoBean
    JwtDecoder jwtDecoder;

    TaskApiClient taskApi;
    NotificationConsumer consumer;
    final AtomicLong eventIds = new AtomicLong(9_007_199_254_741_000L);

    @BeforeEach
    void reset() {
        ADMIN.execute("truncate notification.delivery_work, notification.notification, notification.consumed_event cascade");
        ADMIN.update("update auth.users set banned_until = null, deleted_at = null");
        TASK_API.reset();
        when(jwtDecoder.decode(anyString())).thenAnswer(invocation -> {
            String token = invocation.getArgument(0);
            if (!token.startsWith("user.")) {
                throw new BadJwtException("invalid");
            }
            return Jwt.withTokenValue(token).header("alg", "ES256").subject(token.substring("user.".length()))
                    .claim("role", "authenticated").audience(List.of("authenticated"))
                    .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600)).build();
        });
        taskApi = new TaskApiClient(taskApiRestClient);
        DriverManagerDataSource appDataSource = new DriverManagerDataSource(JDBC_URL, "notification_app", APP_PASSWORD);
        JdbcTemplate app = new JdbcTemplate(appDataSource);
        consumer = new NotificationConsumer(app, new DataSourceTransactionManager(appDataSource),
                new ActiveUserDirectory(app), Clock.systemUTC());
    }

    @AfterAll
    static void stopFake() {
        TASK_API.server.stop(0);
    }

    // ------------------------------------------------------------------ public inbox: current access

    @Nested
    class AccessChecks {

        @Test
        void listsOnlyEntriesWhoseTaskTheRecipientCanAccessNow() throws Exception {
            deliver(TASK_A, ASSIGNEE);
            deliver(TASK_B, ASSIGNEE);
            TASK_API.allow(new AccessCheck(TASK_A, ASSIGNEE));

            mvc.perform(as(ASSIGNEE, get("/api/v1/notifications")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items", hasSize(1)))
                    .andExpect(jsonPath("$.items[0].taskId").value(Long.toString(TASK_A)))
                    .andExpect(jsonPath("$.items[0].id").isString())
                    .andExpect(jsonPath("$.items[0].type").isString())
                    .andExpect(jsonPath("$.items[0].readAt").value(nullValue()))
                    .andExpect(jsonPath("$.items[0].title").doesNotExist())
                    .andExpect(jsonPath("$.total").doesNotExist());
            mvc.perform(as(ASSIGNEE, get("/api/v1/notifications/unread-count")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.count").value(1));
        }

        @Test
        void asksTheTaskApiAboutTheCallerOnlyWithTheServiceCredential() throws Exception {
            deliver(TASK_A, ASSIGNEE);
            TASK_API.allow(new AccessCheck(TASK_A, ASSIGNEE));

            mvc.perform(as(ASSIGNEE, get("/api/v1/notifications"))).andExpect(status().isOk());

            List<Recorded> checks = TASK_API.calls("/internal/v1/authorization/check");
            assertThat(checks).isNotEmpty().allSatisfy(call -> {
                assertThat(call.authorization()).isEqualTo("Bearer " + TASK_API_TOKEN);
                List<String> users = JsonPath.read(call.body(), "$.checks[*].userId");
                assertThat(users).containsOnly(ASSIGNEE.toString());
                List<Object> taskIds = JsonPath.read(call.body(), "$.checks[*].taskId");
                assertThat(taskIds).allSatisfy(id -> assertThat(id).isInstanceOf(String.class));
            });
        }

        @Test
        void neverShowsAnotherRecipientsEntries() throws Exception {
            long creatorEntry = deliver(TASK_A, CREATOR);
            TASK_API.allowEverything();

            mvc.perform(as(OUTSIDER, get("/api/v1/notifications"))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items", hasSize(0)));
            mvc.perform(as(ASSIGNEE, post("/api/v1/notifications/" + creatorEntry + "/read")
                            .header("Idempotency-Key", UUID.randomUUID().toString())))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
            assertThat(ADMIN.queryForObject("select read_at from notification.notification where id = ?", Instant.class,
                    creatorEntry)).isNull();
        }

        @Test
        void hidesEntriesAfterReassignmentAndDoesNotLetTheNewAssigneeSeeThem() throws Exception {
            long entry = deliver(TASK_A, ASSIGNEE);
            TASK_API.allow(new AccessCheck(TASK_A, OUTSIDER)); // the new assignee; the old one lost access

            mvc.perform(as(ASSIGNEE, get("/api/v1/notifications"))).andExpect(jsonPath("$.items", hasSize(0)));
            mvc.perform(as(ASSIGNEE, get("/api/v1/notifications/unread-count"))).andExpect(jsonPath("$.count").value(0));
            mvc.perform(as(OUTSIDER, get("/api/v1/notifications"))).andExpect(jsonPath("$.items", hasSize(0)));
            mvc.perform(as(ASSIGNEE, post("/api/v1/notifications/" + entry + "/read")
                            .header("Idempotency-Key", UUID.randomUUID().toString())))
                    .andExpect(status().isNotFound());
        }

        @Test
        void marksTheCallersOwnEntryReadOnceAndReplaysIdempotently() throws Exception {
            long entry = deliver(TASK_A, ASSIGNEE);
            TASK_API.allowEverything();
            String key = UUID.randomUUID().toString();

            String first = mvc.perform(as(ASSIGNEE, post("/api/v1/notifications/" + entry + "/read").header("Idempotency-Key", key)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.readAt").isString())
                    .andReturn().getResponse().getContentAsString();
            String replay = mvc.perform(as(ASSIGNEE, post("/api/v1/notifications/" + entry + "/read").header("Idempotency-Key", key)))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

            assertThat((String) JsonPath.read(replay, "$.readAt")).isEqualTo(JsonPath.read(first, "$.readAt"));
            mvc.perform(as(ASSIGNEE, get("/api/v1/notifications/unread-count"))).andExpect(jsonPath("$.count").value(0));
        }

        @Test
        void walksLargeInboxesInBatchesOfAtMostOneHundred() throws Exception {
            for (int i = 0; i < 150; i++) {
                deliver(TASK_A + 2L * i, ASSIGNEE);
            }
            TASK_API.allowEverything();

            mvc.perform(as(ASSIGNEE, get("/api/v1/notifications/unread-count")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.count").value(150));

            List<Recorded> checks = TASK_API.calls("/internal/v1/authorization/check");
            assertThat(checks).hasSizeGreaterThanOrEqualTo(2);
            assertThat(checks).allSatisfy(call ->
                    assertThat((List<?>) JsonPath.read(call.body(), "$.checks")).hasSizeBetween(1, TaskApiClient.MAX_BATCH));
        }

        @Test
        void rejectsInactiveUsersEvenWithAValidToken() throws Exception {
            deliver(TASK_A, ASSIGNEE);
            TASK_API.allowEverything();
            ADMIN.update("update auth.users set banned_until = now() + interval '1 day' where id = ?", ASSIGNEE);

            mvc.perform(as(ASSIGNEE, get("/api/v1/notifications")))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
            assertThat(TASK_API.calls("/internal/v1/authorization/check")).isEmpty();
        }
    }

    // ------------------------------------------------------------------ public inbox: failing closed

    @Nested
    class FailingClosed {

        @Test
        void answers503WithoutEntriesWhenTheAuthorizationCheckFails() throws Exception {
            deliver(TASK_A, ASSIGNEE);
            TASK_API.on("/internal/v1/authorization/check", request -> Reply.of(500, "{\"detail\":\"db down at 10.0.0.7\"}"));

            for (String path : List.of("/api/v1/notifications", "/api/v1/notifications/unread-count")) {
                mvc.perform(as(ASSIGNEE, get(path)))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                        .andExpect(jsonPath("$.code").value("DEPENDENCY_UNAVAILABLE"))
                        .andExpect(jsonPath("$.requestId").isNotEmpty())
                        .andExpect(jsonPath("$.items").doesNotExist())
                        .andExpect(jsonPath("$.count").doesNotExist())
                        .andExpect(content().string(not(containsString("10.0.0.7"))))
                        .andExpect(content().string(not(containsString(Long.toString(TASK_A)))));
            }
        }

        @Test
        void answers503WhenTheTaskApiIsUnreachable() throws Exception {
            deliver(TASK_A, ASSIGNEE);
            TASK_API.on("/internal/v1/authorization/check", request -> Reply.disconnect());

            mvc.perform(as(ASSIGNEE, get("/api/v1/notifications")))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DEPENDENCY_UNAVAILABLE"));
        }

        @Test
        void answers503WithinTheFiveSecondDeadlineWhenTheCheckHangs() throws Exception {
            deliver(TASK_A, ASSIGNEE);
            TASK_API.on("/internal/v1/authorization/check", request -> Reply.after(Duration.ofSeconds(8), 200,
                    "{\"results\":[{\"taskId\":\"%d\",\"userId\":\"%s\",\"allowed\":true}]}".formatted(TASK_A, ASSIGNEE)));

            long started = System.nanoTime();
            mvc.perform(as(ASSIGNEE, get("/api/v1/notifications/unread-count")))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DEPENDENCY_UNAVAILABLE"));
            Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

            assertThat(elapsed).isBetween(Duration.ofMillis(4_500), Duration.ofMillis(7_000));
        }

        @Test
        void doesNotMarkReadWhenCurrentAccessCannotBeChecked() throws Exception {
            long entry = deliver(TASK_A, ASSIGNEE);
            TASK_API.on("/internal/v1/authorization/check", request -> Reply.of(503, ""));

            mvc.perform(as(ASSIGNEE, post("/api/v1/notifications/" + entry + "/read")
                            .header("Idempotency-Key", UUID.randomUUID().toString())))
                    .andExpect(status().isServiceUnavailable());
            assertThat(ADMIN.queryForObject("select read_at from notification.notification where id = ?", Instant.class,
                    entry)).isNull();
        }
    }

    // ------------------------------------------------------------------ internal outbox contract

    @Nested
    class OutboxContract {

        static final String CLAIM_TOKEN = "c1aim-7f3e9b2a-5d41-4c8e-a0b6-2f9d1e7c3a58";

        String claimedEventJson(long eventId) {
            return """
                    {"eventId":"%d","schemaVersion":1,"eventType":"task_reassigned","taskId":"%d","actorId":"%s",
                     "occurredAt":"2026-11-20T08:59:55Z","recipientIds":["%s"],"reminder":null,
                     "claimToken":"%s","leaseUntil":"2026-11-20T09:01:00Z"}
                    """.formatted(eventId, TASK_A, CREATOR, ASSIGNEE, CLAIM_TOKEN);
        }

        @Test
        void claimsABoundedBatchWithTheServiceCredential() {
            long eventId = 9_007_199_254_740_997L;
            TASK_API.on("/internal/v1/outbox/claim", request -> Reply.of(200,
                    "{\"events\":[" + claimedEventJson(eventId) + "]}"));

            List<ClaimedEvent> claimed = taskApi.claim("worker-1", 100);

            assertThat(claimed).singleElement().satisfies(event -> {
                assertThat(event.event().eventId()).isEqualTo(eventId);
                assertThat(event.event().taskId()).isEqualTo(TASK_A);
                assertThat(event.event().schemaVersion()).isEqualTo(TaskEvent.SCHEMA_VERSION);
                assertThat(event.event().eventType()).isEqualTo("task_reassigned");
                assertThat(event.event().actorId()).isEqualTo(CREATOR);
                assertThat(event.event().recipientIds()).containsExactly(ASSIGNEE);
                assertThat(event.event().reminder()).isNull();
                assertThat(event.claimToken()).isEqualTo(CLAIM_TOKEN);
                assertThat(event.leaseUntil()).isEqualTo(Instant.parse("2026-11-20T09:01:00Z"));
            });
            Recorded call = TASK_API.calls("/internal/v1/outbox/claim").getFirst();
            assertThat(call.method()).isEqualTo("POST");
            assertThat(call.authorization()).isEqualTo("Bearer " + TASK_API_TOKEN);
            assertThat((String) JsonPath.read(call.body(), "$.workerId")).isEqualTo("worker-1");
            assertThat((Integer) JsonPath.read(call.body(), "$.batchSize")).isEqualTo(100);
        }

        @Test
        void readsReminderEvents() {
            TASK_API.on("/internal/v1/outbox/claim", request -> Reply.of(200, """
                    {"events":[{"eventId":"12","schemaVersion":1,"eventType":"overdue","taskId":"%d","actorId":null,
                     "occurredAt":"2026-11-20T09:00:00Z","recipientIds":["%s"],
                     "reminder":{"type":"overdue","dueAt":"2026-11-20T09:00:00Z"},
                     "claimToken":"%s","leaseUntil":"2026-11-20T09:01:00Z"}]}
                    """.formatted(TASK_A, ASSIGNEE, CLAIM_TOKEN)));

            TaskEvent event = taskApi.claim("worker-1", 10).getFirst().event();

            assertThat(event.actorId()).isNull();
            assertThat(event.reminder()).isEqualTo(new TaskEvent.Reminder("overdue", Instant.parse("2026-11-20T09:00:00Z")));
        }

        @Test
        void refusesBatchSizesOutsideOneToOneHundredWithoutCalling() {
            assertThatThrownBy(() -> taskApi.claim("worker-1", 101)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> taskApi.claim("worker-1", 0)).isInstanceOf(IllegalArgumentException.class);
            assertThat(TASK_API.calls("/internal/v1/outbox/claim")).isEmpty();
        }

        @Test
        void acknowledgesEveryOriginalRecipientWithTheClaimToken() {
            TASK_API.on("/internal/v1/outbox/12/ack", request -> Reply.of(204, ""));
            Map<UUID, RecipientOutcome> outcomes = new LinkedHashMap<>();
            outcomes.put(ASSIGNEE, RecipientOutcome.DELIVERED);
            outcomes.put(OUTSIDER, RecipientOutcome.SUPPRESSED);

            taskApi.acknowledge(12, CLAIM_TOKEN, outcomes);

            String body = TASK_API.calls("/internal/v1/outbox/12/ack").getFirst().body();
            assertThat((String) JsonPath.read(body, "$.claimToken")).isEqualTo(CLAIM_TOKEN);
            assertThat((List<String>) JsonPath.read(body, "$.outcomes[?(@.recipientId=='" + ASSIGNEE + "')].outcome"))
                    .containsExactly("delivered");
            assertThat((List<String>) JsonPath.read(body, "$.outcomes[?(@.recipientId=='" + OUTSIDER + "')].outcome"))
                    .containsExactly("suppressed");
        }

        @Test
        void reportsAStaleClaimOnAcknowledgment() {
            TASK_API.on("/internal/v1/outbox/12/ack", request -> Reply.of(409,
                    "{\"code\":\"STALE_VERSION\",\"status\":409}"));

            assertThatThrownBy(() -> taskApi.acknowledge(12, CLAIM_TOKEN, Map.of(ASSIGNEE, RecipientOutcome.DELIVERED)))
                    .isInstanceOf(StaleClaimException.class);
        }

        @Test
        void retriesWithASanitizedFailureCode() {
            TASK_API.on("/internal/v1/outbox/12/retry", request -> Reply.of(204, ""));

            taskApi.retry(12, CLAIM_TOKEN, "directory_unavailable");

            String body = TASK_API.calls("/internal/v1/outbox/12/retry").getFirst().body();
            assertThat((String) JsonPath.read(body, "$.claimToken")).isEqualTo(CLAIM_TOKEN);
            assertThat((String) JsonPath.read(body, "$.failureCode")).isEqualTo("directory_unavailable");
        }

        @Test
        void refusesFreeTextFailureCodesWithoutCalling() {
            assertThatThrownBy(() -> taskApi.retry(12, CLAIM_TOKEN, "Connection to db:5432 refused for 'Quarterly report'"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(TASK_API.calls("/internal/v1/outbox/12/retry")).isEmpty();
        }

        @Test
        void resolvesTheCurrentlyApplicableOriginalRecipients() {
            TASK_API.on("/internal/v1/outbox/12/resolve", request -> Reply.of(200,
                    "{\"eventId\":\"12\",\"recipients\":[\"%s\"],\"suppressed\":[\"%s\"]}".formatted(ASSIGNEE, OUTSIDER)));

            ResolvedEvent resolved = taskApi.resolve(12, CLAIM_TOKEN);

            assertThat(resolved).isEqualTo(new ResolvedEvent(12, List.of(ASSIGNEE), List.of(OUTSIDER)));
            assertThat((String) JsonPath.read(TASK_API.calls("/internal/v1/outbox/12/resolve").getFirst().body(), "$.claimToken"))
                    .isEqualTo(CLAIM_TOKEN);
        }

        @Test
        void reportsAStaleClaimOnRetryAndResolve() {
            TASK_API.on("/internal/v1/outbox/12/retry", request -> Reply.of(409, "{\"code\":\"STALE_VERSION\"}"));
            TASK_API.on("/internal/v1/outbox/12/resolve", request -> Reply.of(409, "{\"code\":\"STALE_VERSION\"}"));

            assertThatThrownBy(() -> taskApi.retry(12, CLAIM_TOKEN, "timeout")).isInstanceOf(StaleClaimException.class);
            assertThatThrownBy(() -> taskApi.resolve(12, CLAIM_TOKEN)).isInstanceOf(StaleClaimException.class);
        }

        @Test
        void checksAccessInBatchesOfAtMostOneHundredPairs() {
            TASK_API.allowEverything();
            List<AccessCheck> checks = IntStream.range(0, 250)
                    .mapToObj(i -> new AccessCheck(TASK_A + i, i % 2 == 0 ? ASSIGNEE : CREATOR)).toList();

            Set<AccessCheck> allowed = taskApi.checkAccess(checks);

            assertThat(allowed).containsExactlyInAnyOrderElementsOf(checks);
            assertThat(TASK_API.calls("/internal/v1/authorization/check"))
                    .extracting(call -> ((List<?>) JsonPath.read(call.body(), "$.checks")).size())
                    .containsExactly(100, 100, 50);
        }

        @Test
        void returnsOnlyTheAllowedPairs() {
            TASK_API.allow(new AccessCheck(TASK_A, ASSIGNEE));

            assertThat(taskApi.checkAccess(List.of(new AccessCheck(TASK_A, ASSIGNEE), new AccessCheck(TASK_B, ASSIGNEE))))
                    .containsExactly(new AccessCheck(TASK_A, ASSIGNEE));
        }
    }

    // ------------------------------------------------------------------ deadlines and visible dependency failures

    @Nested
    class DependencyFailures {

        @Test
        void timesOutAfterFiveSecondsAndSendsAnUnsafePostOnlyOnce() {
            TASK_API.on("/internal/v1/outbox/claim", request -> Reply.after(Duration.ofSeconds(8), 200, "{\"events\":[]}"));

            long started = System.nanoTime();
            assertThatThrownBy(() -> taskApi.claim("worker-1", 10)).isInstanceOf(TaskApiUnavailableException.class);
            Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

            assertThat(elapsed).isBetween(Duration.ofMillis(4_500), Duration.ofMillis(7_000));
            assertThat(TASK_API.calls("/internal/v1/outbox/claim")).hasSize(1);
        }

        @Test
        void connectFailuresAreDependencyFailures() throws Exception {
            int closedPort;
            try (ServerSocket socket = new ServerSocket(0)) {
                closedPort = socket.getLocalPort();
            }
            TaskApiClient unreachable = new TaskApiClient(taskApiRestClient.mutate()
                    .baseUrl("http://127.0.0.1:" + closedPort + "/internal/v1").build());

            assertThatThrownBy(() -> unreachable.checkAccess(List.of(new AccessCheck(TASK_A, ASSIGNEE))))
                    .isInstanceOf(TaskApiUnavailableException.class);
        }

        @Test
        void serverErrorsAndRateLimitsAreDependencyFailuresThatLeakNothing() {
            TASK_API.on("/internal/v1/outbox/claim", request -> Reply.of(500, "{\"detail\":\"secret stack at 10.0.0.7\"}"));
            Throwable serverError = catchThrowable(() -> taskApi.claim("worker-1", 10));
            TASK_API.on("/internal/v1/outbox/claim", request -> Reply.of(429, ""));
            Throwable rateLimited = catchThrowable(() -> taskApi.claim("worker-1", 10));

            for (Throwable failure : List.of(serverError, rateLimited)) {
                assertThat(failure).isInstanceOf(TaskApiUnavailableException.class);
                assertThat(failure.getMessage()).doesNotContain(TASK_API_TOKEN).doesNotContain("10.0.0.7");
            }
        }

        @Test
        void neverRetriesAFailedAcknowledgmentByItself() {
            TASK_API.on("/internal/v1/outbox/12/ack", request -> Reply.of(503, ""));

            assertThatThrownBy(() -> taskApi.acknowledge(12, "token-0123456789abcdef", Map.of(ASSIGNEE, RecipientOutcome.DELIVERED)))
                    .isInstanceOf(TaskApiUnavailableException.class);
            assertThat(TASK_API.calls("/internal/v1/outbox/12/ack")).hasSize(1);
        }

        @Test
        void taskApiOutagesDoNotAffectTheOperatorProbesOrLeakIntoThem() throws Exception {
            TASK_API.on("/internal/v1/authorization/check", request -> Reply.disconnect());

            mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk())
                    .andExpect(content().string(not(containsString(TASK_API_TOKEN))));
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Consumes an assignment event for {@code recipient}; returns its inbox entry ID. */
    long deliver(long taskId, UUID recipient) {
        UUID actor = recipient.equals(CREATOR) ? ASSIGNEE : CREATOR;
        TaskEvent event = new TaskEvent(eventIds.incrementAndGet(), 1, "task_reassigned", taskId, actor,
                Instant.now().minusSeconds(5), List.of(recipient), null);
        ConsumeResult result = consumer.consume(event, List.of(recipient));
        assertThat(result.outcomes()).containsEntry(recipient, RecipientOutcome.DELIVERED);
        return ADMIN.queryForObject(
                "select id from notification.notification where source_event_id = ? and recipient_id = ?",
                Long.class, event.eventId(), recipient);
    }

    static MockHttpServletRequestBuilder as(UUID user, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer user." + user);
    }

    static void migrate() {
        try {
            ADMIN.execute(Files.readString(Path.of("src/test/resources/db/supabase-stub.sql")));
            ExecResult bootstrap = POSTGRES.execInContainer("psql", "-q", "-v", "ON_ERROR_STOP=1",
                    "-U", POSTGRES.getUsername(), "-d", POSTGRES.getDatabaseName(),
                    "-v", "identity_owner_password=identity-owner-test",
                    "-v", "task_owner_password=task-owner-test",
                    "-v", "task_app_password=task-app-test",
                    "-v", "notification_owner_password=" + OWNER_PASSWORD,
                    "-v", "notification_app_password=" + APP_PASSWORD,
                    "-f", "/bootstrap.sql");
            assertThat(bootstrap.getExitCode()).as("bootstrap.sql: %s", bootstrap.getStderr()).isZero();
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
        Flyway.configure()
                .dataSource(JDBC_URL, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("filesystem:../../infra/identity/migrations")
                .schemas("identity").createSchemas(false).table("bootstrap_schema_history")
                .load().migrate();
        ADMIN.update("insert into identity.settings (default_time_zone) values ('Europe/Berlin')");
        Flyway.configure()
                .dataSource(JDBC_URL, "notification_owner", OWNER_PASSWORD)
                .locations("filesystem:src/main/resources/db/migration")
                .schemas("notification").defaultSchema("notification").createSchemas(false)
                .table("flyway_schema_history").outOfOrder(false)
                .load().migrate();
    }

    static UUID directoryUser(String email) {
        UUID id = UUID.randomUUID();
        ADMIN.update("insert into auth.users (id, email, email_confirmed_at) values (?, ?, now())", id, email);
        return id;
    }

    // ------------------------------------------------------------------ fake task API

    record Recorded(String method, String path, String authorization, String body) {
    }

    /** A canned answer: status and body, optionally after a delay, or a dropped connection. */
    record Reply(int status, String body, Duration delay, boolean dropConnection) {

        static Reply of(int status, String body) {
            return new Reply(status, body, Duration.ZERO, false);
        }

        static Reply after(Duration delay, int status, String body) {
            return new Reply(status, body, delay, false);
        }

        static Reply disconnect() {
            return new Reply(0, "", Duration.ZERO, true);
        }
    }

    /**
     * The task API's internal surface on a real loopback port. Unconfigured claims return no
     * events, so a background worker in the context stays idle; {@code /authorization/check}
     * answers from the allowed set unless overridden.
     */
    static final class FakeTaskApi {

        final HttpServer server;
        final List<Recorded> requests = new CopyOnWriteArrayList<>();
        final Map<String, Function<Recorded, Reply>> routes = new ConcurrentHashMap<>();
        final Set<AccessCheck> allowed = ConcurrentHashMap.newKeySet();
        volatile boolean allowAll;

        private FakeTaskApi(HttpServer server) {
            this.server = server;
        }

        static FakeTaskApi start() {
            try {
                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                FakeTaskApi fake = new FakeTaskApi(server);
                server.createContext("/", fake::handle);
                server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
                server.start();
                return fake;
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void reset() {
            routes.clear();
            allowed.clear();
            allowAll = false;
            requests.clear();
        }

        void on(String path, Function<Recorded, Reply> reply) {
            routes.put(path, reply);
        }

        void allow(AccessCheck check) {
            allowed.add(check);
        }

        void allowEverything() {
            allowAll = true;
        }

        List<Recorded> calls(String path) {
            return requests.stream().filter(r -> r.path().equals(path)).toList();
        }

        private void handle(HttpExchange exchange) throws IOException {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Recorded recorded = new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"), body);
            requests.add(recorded);
            Reply reply = routes.getOrDefault(recorded.path(), this::defaultReply).apply(recorded);
            if (reply.dropConnection()) {
                exchange.close();
                return;
            }
            if (!reply.delay().isZero()) {
                try {
                    Thread.sleep(reply.delay());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            try {
                exchange.sendResponseHeaders(reply.status(), reply.status() == 204 || bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0 && reply.status() != 204) {
                    exchange.getResponseBody().write(bytes);
                }
            } catch (IOException clientGone) {
                // The client timed out first; nothing to answer.
            } finally {
                exchange.close();
            }
        }

        private Reply defaultReply(Recorded request) {
            if (request.path().equals("/internal/v1/outbox/claim")) {
                return Reply.of(200, "{\"events\":[]}");
            }
            if (request.path().equals("/internal/v1/authorization/check")) {
                List<String> taskIds = JsonPath.read(request.body(), "$.checks[*].taskId");
                List<String> userIds = JsonPath.read(request.body(), "$.checks[*].userId");
                List<String> results = new ArrayList<>();
                for (int i = 0; i < taskIds.size(); i++) {
                    AccessCheck check = new AccessCheck(Long.parseLong(taskIds.get(i)), UUID.fromString(userIds.get(i)));
                    boolean ok = allowAll || allowed.contains(check);
                    results.add("{\"taskId\":\"%s\",\"userId\":\"%s\",\"allowed\":%s}".formatted(taskIds.get(i), userIds.get(i), ok));
                }
                return Reply.of(200, "{\"results\":[" + String.join(",", results) + "]}");
            }
            if (request.path().equals("/internal/v1/reminders/evaluate")) {
                return Reply.of(204, "");
            }
            return Reply.of(404, "{\"code\":\"NOT_FOUND\"}");
        }
    }
}
