package com.example.tasks.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.tasks.domain.Deadline;
import com.example.tasks.domain.Priority;
import com.example.tasks.domain.Task;
import com.example.tasks.domain.TaskStatus;
import com.example.tasks.operations.ApiException;
import com.example.tasks.operations.ProblemCode;
import com.example.tasks.persistence.TaskQueries.TaskPosition;
import com.example.tasks.persistence.TaskQueries.View;
import com.example.tasks.persistence.TaskSearchRepository.Sort;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TaskListQueryTest {

    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");

    @Test
    void defaultsToFirstPageOf25SortedByEarliestDeadline() {
        TaskListQuery query = parse(params("view", "assigned"));

        assertThat(query.limit()).isEqualTo(25);
        assertThat(query.after()).isNull();
        assertThat(query.search().view()).isEqualTo(View.ASSIGNED);
        assertThat(query.search().sort()).isEqualTo(Sort.DUE_ASC);
        assertThat(query.search().statuses()).isEmpty();
    }

    @Test
    void parsesEveryAllowlistedFilter() {
        UUID assignee = UUID.randomUUID();
        Map<String, String[]> params = params("view", "created", "query", "  budget  ", "assigneeId", assignee.toString(),
                "dueFrom", "2026-03-01", "dueTo", "2026-03-31", "sort", "dueDesc", "limit", "100");
        params.put("status", new String[] {"todo", "blocked", "todo"});
        params.put("priority", new String[] {"high"});

        TaskListQuery query = parse(params);

        assertThat(query.limit()).isEqualTo(100);
        assertThat(query.search().query()).isEqualTo("budget");
        assertThat(query.search().statuses()).isEqualTo(Set.of(TaskStatus.TODO, TaskStatus.BLOCKED));
        assertThat(query.search().priorities()).isEqualTo(Set.of(Priority.HIGH));
        assertThat(query.search().assigneeId()).isEqualTo(assignee);
        assertThat(query.search().dueFrom()).isEqualTo(LocalDate.parse("2026-03-01"));
        assertThat(query.search().viewerZone()).isEqualTo(BERLIN);
        assertThat(query.search().sort()).isEqualTo(Sort.DUE_DESC);
    }

    @Test
    void readsTheViewerZoneOnlyForDateFilters() {
        AtomicInteger lookups = new AtomicInteger();
        TaskListQuery.parse(params("view", "assigned", "noDeadline", "true"), () -> {
            lookups.incrementAndGet();
            return BERLIN;
        });
        assertThat(lookups).hasValue(0);
    }

    @Test
    void noDeadlineExcludesADateRange() {
        assertField(params("view", "assigned", "noDeadline", "true", "dueFrom", "2026-01-01"), "noDeadline", "CONFLICTING_FILTERS");
        assertField(params("view", "assigned", "noDeadline", "true", "dueTo", "2026-01-01"), "noDeadline", "CONFLICTING_FILTERS");
        assertThat(parse(params("view", "assigned", "noDeadline", "false", "dueTo", "2026-01-01")).search().noDeadline())
                .isFalse();
    }

    @Test
    void rejectsMalformedValues() {
        assertField(params(), "view", "INVALID_VIEW");
        assertField(params("view", "everyone"), "view", "INVALID_VIEW");
        assertField(params("view", "assigned", "status", "open"), "status", "INVALID_STATUS");
        assertField(params("view", "assigned", "priority", "urgent"), "priority", "INVALID_PRIORITY");
        assertField(params("view", "assigned", "assigneeId", "not-a-uuid"), "assigneeId", "INVALID_USER_ID");
        assertField(params("view", "assigned", "dueFrom", "2026-02-30"), "dueFrom", "INVALID_DATE");
        assertField(params("view", "assigned", "dueTo", "2026-1-5"), "dueTo", "INVALID_DATE");
        assertField(params("view", "assigned", "dueFrom", "2026-02-02", "dueTo", "2026-02-01"), "dueTo", "INVALID_DATE_RANGE");
        assertField(params("view", "assigned", "noDeadline", "yes"), "noDeadline", "INVALID_BOOLEAN");
        assertField(params("view", "assigned", "sort", "title"), "sort", "UNSUPPORTED_SORT");
        assertField(params("view", "assigned", "query", "   "), "query", "INVALID_QUERY");
        assertField(params("view", "assigned", "query", "x".repeat(201)), "query", "INVALID_QUERY");
    }

    @Test
    void enforcesTheLimitBounds() {
        assertField(params("view", "assigned", "limit", "0"), "limit", "OUT_OF_RANGE");
        assertField(params("view", "assigned", "limit", "101"), "limit", "OUT_OF_RANGE");
        assertField(params("view", "assigned", "limit", "ten"), "limit", "OUT_OF_RANGE");
        assertThat(parse(params("view", "assigned", "limit", "1")).limit()).isEqualTo(1);
    }

    @Test
    void rejectsUnknownAndRepeatedParameters() {
        assertThatThrownBy(() -> parse(params("view", "assigned", "creatorId", UUID.randomUUID().toString())))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ProblemCode.VALIDATION_FAILED));
        Map<String, String[]> repeated = params();
        repeated.put("view", new String[] {"assigned", "created"});
        assertField(repeated, "view", "REPEATED_PARAMETER");
    }

    @Test
    void cursorRoundTripsUnderTheSameSearch() {
        Map<String, String[]> params = params("view", "assigned", "query", "budget", "dueFrom", "2026-01-01");
        TaskListQuery first = parse(params);
        Instant due = Instant.parse("2026-01-05T10:00:00Z");
        Instant created = Instant.parse("2025-12-01T08:00:00Z");
        String cursor = first.nextCursor(task(42L, due, created));

        params.put("cursor", new String[] {cursor});
        assertThat(parse(params).after()).isEqualTo(new TaskPosition(due, created, 42L));
    }

    @Test
    void cursorOfAnUndatedTaskKeepsANullDeadline() {
        Map<String, String[]> params = params("view", "created");
        Instant created = Instant.parse("2025-12-01T08:00:00Z");
        String cursor = parse(params).nextCursor(task(7L, null, created));
        params.put("cursor", new String[] {cursor});
        assertThat(parse(params).after()).isEqualTo(new TaskPosition(null, created, 7L));
    }

    @Test
    void cursorIsBoundToEverySearchCondition() {
        String cursor = parse(params("view", "assigned", "query", "budget")).nextCursor(
                task(1L, null, Instant.parse("2025-12-01T08:00:00Z")));

        for (Map<String, String[]> other : new Map[] {
                params("view", "created", "query", "budget"),
                params("view", "assigned", "query", "budgets"),
                params("view", "assigned", "query", "budget", "sort", "dueDesc"),
                params("view", "assigned", "query", "budget", "status", "done"),
                params("view", "assigned", "query", "budget", "noDeadline", "true")}) {
            other.put("cursor", new String[] {cursor});
            assertField(other, "cursor", "INVALID_CURSOR");
        }
    }

    @Test
    void cursorNeverRevealsTheFreeText() {
        String cursor = parse(params("view", "assigned", "query", "secret-term")).nextCursor(
                task(1L, null, Instant.parse("2025-12-01T08:00:00Z")));
        String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        for (String part : decoded.split("\\.")) {
            assertThat(new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8)).doesNotContain("secret-term");
        }
    }

    @Test
    void rejectsTamperedCursors() {
        assertField(params("view", "assigned", "cursor", "not base64!"), "cursor", "INVALID_CURSOR");
        String forged = RequestValues.cursor(TaskListQuery.scope(parse(params("view", "assigned")).search()),
                "", "2025-12-01T08:00:00Z", "-5");
        assertField(params("view", "assigned", "cursor", forged), "cursor", "INVALID_CURSOR");
    }

    private static TaskListQuery parse(Map<String, String[]> params) {
        return TaskListQuery.parse(params, () -> BERLIN);
    }

    private static void assertField(Map<String, String[]> params, String field, String code) {
        assertThatThrownBy(() -> parse(params)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ProblemCode.VALIDATION_FAILED);
            assertThat(e.fieldErrors()).anySatisfy(error -> {
                assertThat(error.field()).isEqualTo(field);
                assertThat(error.code()).isEqualTo(code);
            });
        });
    }

    private static Map<String, String[]> params(String... pairs) {
        Map<String, String[]> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], new String[] {pairs[i + 1]});
        }
        return map;
    }

    private static Task task(long id, Instant dueAt, Instant createdAt) {
        return new Task(id, UUID.randomUUID(), UUID.randomUUID(), "Task", "", Priority.NORMAL, TaskStatus.TODO,
                dueAt == null ? null : new Deadline(dueAt, BERLIN), null, null, createdAt, createdAt, null, 1);
    }
}
