package com.example.tasks.api;

import static com.example.tasks.api.TaskApiIntegrationTestAccess.ADMIN;
import static com.example.tasks.api.TaskApiIntegrationTestAccess.APP_PASSWORD;
import static com.example.tasks.api.TaskApiIntegrationTestAccess.ASSIGNEE;
import static com.example.tasks.api.TaskApiIntegrationTestAccess.CREATOR;
import static com.example.tasks.api.TaskApiIntegrationTestAccess.JDBC_URL;
import static com.example.tasks.api.TaskApiIntegrationTestAccess.OUTSIDER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The internal delivery surface (T090) end to end against real PostgreSQL with the V4 schema:
 * envelopes written by public task mutations (T089), claim/resolve/ack/retry through
 * {@code /internal/v1} with the notification credential and claim-token fencing, reminder
 * evaluation (T091), the authorization check, and the database-level guarantees (failure records,
 * permanent reminder identities). Shares the migrated container of {@link TaskApiIntegrationTest}.
 */
@SpringBootTest(properties = {
        "management.server.port=",
        "tasks.reminders.enabled=false",
        "internal.callers.notifications.token=notifications-token-0123456789",
        "internal.callers.notifications.scopes=outbox,reminders,authorization",
        "internal.callers.operator.token=operator-token-0123456789",
        "internal.callers.operator.scopes=operator"})
@AutoConfigureMockMvc
class InternalDeliveryIntegrationTest {

    static final String WORKER = "Bearer notifications-token-0123456789";

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> JDBC_URL);
        registry.add("spring.datasource.username", () -> "task_app");
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
        registry.add("tasks.default-time-zone", () -> "Europe/Berlin");
    }

    @Autowired
    MockMvc mvc;

    @MockitoBean
    JwtDecoder jwtDecoder;

    @BeforeEach
    void reset() {
        ADMIN.execute("truncate task.mutation_receipt, task.activity_event, task.deadline_request, task.task cascade");
        ADMIN.update("update auth.users set banned_until = null, deleted_at = null");
        when(jwtDecoder.decode(anyString())).thenAnswer(invocation -> {
            String token = invocation.getArgument(0);
            if (!token.startsWith("user.")) {
                throw new BadJwtException("invalid");
            }
            return Jwt.withTokenValue(token).header("alg", "ES256").subject(token.substring("user.".length()))
                    .claim("role", "authenticated").audience(List.of("authenticated"))
                    .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600)).build();
        });
    }

    // ------------------------------------------------------------------ envelopes and claims

    @Test
    void aTaskMutationCommitsAnEnvelopeThatClaimsWithoutTaskText() throws Exception {
        String taskId = createTask("Quarterly report for the board", null);

        String body = claim(10).andExpect(status().isOk())
                .andExpect(jsonPath("$.events", hasSize(1)))
                .andExpect(jsonPath("$.events[0].eventId").isString())
                .andExpect(jsonPath("$.events[0].taskId").value(taskId))
                .andExpect(jsonPath("$.events[0].eventType").value("task_assigned"))
                .andExpect(jsonPath("$.events[0].schemaVersion").value(1))
                .andExpect(jsonPath("$.events[0].actorId").value(CREATOR.toString()))
                .andExpect(jsonPath("$.events[0].recipientIds[0]").value(ASSIGNEE.toString()))
                .andExpect(jsonPath("$.events[0].reminder").value(nullValue()))
                .andExpect(jsonPath("$.events[0].claimToken").isString())
                .andExpect(content().string(not(containsString("Quarterly"))))
                .andReturn().getResponse().getContentAsString();

        String leaseUntil = JsonPath.read(body, "$.events[0].leaseUntil");
        assertThat(Instant.parse(leaseUntil)).isAfter(Instant.now().plusSeconds(50));
        claim(10).andExpect(jsonPath("$.events", hasSize(0)));
    }

    @Test
    void resolveAckAndReplayWithFencing() throws Exception {
        createTask("Fenced", null);
        String body = claim(1).andReturn().getResponse().getContentAsString();
        String eventId = JsonPath.read(body, "$.events[0].eventId");
        String token = JsonPath.read(body, "$.events[0].claimToken");

        internal(post("/internal/v1/outbox/" + eventId + "/resolve"), "{\"claimToken\":\"%s\"}".formatted(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eventId").value(eventId))
                .andExpect(jsonPath("$.recipients[0]").value(ASSIGNEE.toString()))
                .andExpect(jsonPath("$.suppressed", hasSize(0)));
        internal(post("/internal/v1/outbox/" + eventId + "/ack"), ack("wrong-token-0123456789abcdef", ASSIGNEE, "delivered"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STALE_VERSION"));
        internal(post("/internal/v1/outbox/" + eventId + "/ack"), ack(token, OUTSIDER, "delivered"))
                .andExpect(status().isUnprocessableContent());

        internal(post("/internal/v1/outbox/" + eventId + "/ack"), ack(token, ASSIGNEE, "delivered"))
                .andExpect(status().isNoContent());
        internal(post("/internal/v1/outbox/" + eventId + "/ack"), ack(token, ASSIGNEE, "delivered"))
                .andExpect(status().isNoContent());

        Map<String, Object> row = ADMIN.queryForMap(
                "select state, outcomes::text as outcomes, acknowledged_at from task.task_outbox where event_id = ?",
                Long.parseLong(eventId));
        assertThat(row.get("state")).isEqualTo("acknowledged");
        assertThat((String) row.get("outcomes")).contains(ASSIGNEE + "\": \"delivered");
        assertThat(row.get("acknowledged_at")).isNotNull();
    }

    @Test
    void retryValidatesTheFailureCodeAndBacksOff() throws Exception {
        createTask("Retried", null);
        String body = claim(1).andReturn().getResponse().getContentAsString();
        String eventId = JsonPath.read(body, "$.events[0].eventId");
        String token = JsonPath.read(body, "$.events[0].claimToken");

        internal(post("/internal/v1/outbox/" + eventId + "/retry"),
                "{\"claimToken\":\"%s\",\"failureCode\":\"Connection refused to db\"}".formatted(token))
                .andExpect(status().isUnprocessableContent());
        internal(post("/internal/v1/outbox/" + eventId + "/retry"),
                "{\"claimToken\":\"%s\",\"failureCode\":\"directory_unavailable\"}".formatted(token))
                .andExpect(status().isNoContent());

        Map<String, Object> row = ADMIN.queryForMap(
                "select state, last_error, available_at > now() as later from task.task_outbox where event_id = ?",
                Long.parseLong(eventId));
        assertThat(row).containsEntry("state", "pending").containsEntry("last_error", "directory_unavailable")
                .containsEntry("later", true);
    }

    @Test
    void anAbandonedLastLeaseBecomesARecordedFailure() throws Exception {
        createTask("Abandoned", null);
        long eventId = ADMIN.queryForObject("select event_id from task.task_outbox", Long.class);
        ADMIN.update("""
                update task.task_outbox set state = 'leased', attempt_count = 10, claim_token = repeat('t', 43),
                    lease_until = now() - interval '1 second' where event_id = ?
                """, eventId);

        claim(10).andExpect(jsonPath("$.events", hasSize(0)));

        assertThat(ADMIN.queryForObject("select state from task.task_outbox where event_id = ?", String.class, eventId))
                .isEqualTo("failed");
        assertThat(ADMIN.queryForMap("select failure_code, attempts from task.delivery_failure where event_id = ?", eventId))
                .containsEntry("failure_code", "lease_expired").containsEntry("attempts", 10);
    }

    @Test
    void claimsAreBoundedAndValidated() throws Exception {
        claim(101).andExpect(status().isUnprocessableContent());
        claim(0).andExpect(status().isUnprocessableContent());
        internal(post("/internal/v1/outbox/claim"), "{\"workerId\":\"w 1 <script>\",\"batchSize\":5}")
                .andExpect(status().isUnprocessableContent());
        internal(post("/internal/v1/outbox/0/ack"), ack("x", ASSIGNEE, "delivered")).andExpect(status().isUnprocessableContent());
        internal(post("/internal/v1/outbox/999999/ack"), ack("x", ASSIGNEE, "delivered")).andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------ credentials

    @Test
    void onlyTheNotificationCredentialMayUseTheDeliverySurface() throws Exception {
        mvc.perform(post("/internal/v1/outbox/claim").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"workerId\":\"w\",\"batchSize\":1}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/v1/outbox/claim").header(HttpHeaders.AUTHORIZATION, "Bearer user." + CREATOR)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"workerId\":\"w\",\"batchSize\":1}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/v1/outbox/claim").header(HttpHeaders.AUTHORIZATION, "Bearer operator-token-0123456789")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"workerId\":\"w\",\"batchSize\":1}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/internal/v1/outbox/claim").header(HttpHeaders.AUTHORIZATION, WORKER))
                .andExpect(status().is4xxClientError());
    }

    // ------------------------------------------------------------------ reminders

    @Test
    void reminderEvaluationIsIdempotentAndClaimsAsAReminderEvent() throws Exception {
        ZoneId berlin = ZoneId.of("Europe/Berlin");
        String due = LocalDateTime.now(berlin).plusHours(3).truncatedTo(ChronoUnit.MINUTES)
                .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        String taskId = createTask("Due soon", due);
        claim(10); // the assignment envelope

        internal(post("/internal/v1/reminders/evaluate"), "").andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(1));
        internal(post("/internal/v1/reminders/evaluate"), "").andExpect(jsonPath("$.created").value(0));

        claim(10).andExpect(jsonPath("$.events", hasSize(1)))
                .andExpect(jsonPath("$.events[0].eventType").value("due_soon"))
                .andExpect(jsonPath("$.events[0].taskId").value(taskId))
                .andExpect(jsonPath("$.events[0].actorId").value(nullValue()))
                .andExpect(jsonPath("$.events[0].reminder.type").value("due_soon"))
                .andExpect(jsonPath("$.events[0].recipientIds[0]").value(ASSIGNEE.toString()));
        assertThat(ADMIN.queryForObject("select count(*) from task.reminder_identity", Long.class)).isEqualTo(1);
    }

    @Test
    void reminderIdentitiesCannotBeDeletedByTheRuntimeRole() throws Exception {
        ZoneId berlin = ZoneId.of("Europe/Berlin");
        createTask("Permanent", LocalDateTime.now(berlin).plusHours(2).truncatedTo(ChronoUnit.MINUTES)
                .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        internal(post("/internal/v1/reminders/evaluate"), "").andExpect(jsonPath("$.created").value(1));
        JdbcTemplate app = new JdbcTemplate(new DriverManagerDataSource(JDBC_URL, "task_app", APP_PASSWORD));

        assertThatThrownBy(() -> app.update("delete from task.reminder_identity")).rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.update("delete from task.delivery_failure")).rootCause().hasMessageContaining("permission denied");
    }

    // ------------------------------------------------------------------ authorization check

    @Test
    void authorizationCheckAnswersAllowedOrDeniedOnly() throws Exception {
        String taskId = createTask("Checked", null);

        internal(post("/internal/v1/authorization/check"), """
                {"checks":[{"taskId":"%s","userId":"%s"},{"taskId":"%s","userId":"%s"},
                           {"taskId":"%s","userId":"%s"},{"taskId":"9223372036854775807","userId":"%s"}]}
                """.formatted(taskId, CREATOR, taskId, ASSIGNEE, taskId, OUTSIDER, CREATOR))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[*].allowed").value(org.hamcrest.Matchers.contains(true, true, false, false)))
                .andExpect(jsonPath("$.results[0].taskId").value(taskId))
                .andExpect(content().string(not(containsString("Checked"))));

        ADMIN.update("update auth.users set banned_until = now() + interval '1 day' where id = ?", ASSIGNEE);
        internal(post("/internal/v1/authorization/check"),
                "{\"checks\":[{\"taskId\":\"%s\",\"userId\":\"%s\"}]}".formatted(taskId, ASSIGNEE))
                .andExpect(jsonPath("$.results[0].allowed").value(false));
    }

    @Test
    void authorizationCheckIsBoundedToOneHundredPairs() throws Exception {
        String pairs = IntStream.range(0, 101).mapToObj(i -> "{\"taskId\":\"%d\",\"userId\":\"%s\"}".formatted(i + 1, CREATOR))
                .collect(Collectors.joining(","));
        internal(post("/internal/v1/authorization/check"), "{\"checks\":[" + pairs + "]}")
                .andExpect(status().isUnprocessableContent());
        internal(post("/internal/v1/authorization/check"), "{\"checks\":[]}").andExpect(status().isUnprocessableContent());
    }

    // ------------------------------------------------------------------ helpers

    String createTask(String title, String dueAt) throws Exception {
        String due = dueAt == null ? "" : ",\"dueAt\":\"%s\",\"dueTimeZone\":\"Europe/Berlin\"".formatted(dueAt);
        String body = mvc.perform(post("/api/v1/tasks").header(HttpHeaders.AUTHORIZATION, "Bearer user." + CREATOR)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"%s\",\"assigneeId\":\"%s\"%s}".formatted(title, ASSIGNEE, due)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    ResultActions claim(int batchSize) throws Exception {
        return internal(post("/internal/v1/outbox/claim"), "{\"workerId\":\"worker-1\",\"batchSize\":%d}".formatted(batchSize));
    }

    ResultActions internal(MockHttpServletRequestBuilder request, String body) throws Exception {
        return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, WORKER).contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    static String ack(String token, UUID recipient, String outcome) {
        return "{\"claimToken\":\"%s\",\"outcomes\":[{\"recipientId\":\"%s\",\"outcome\":\"%s\"}]}"
                .formatted(token, recipient, outcome);
    }
}
