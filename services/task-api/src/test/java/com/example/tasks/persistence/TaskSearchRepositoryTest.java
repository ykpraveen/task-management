package com.example.tasks.persistence;

import static com.example.tasks.api.TaskApiIntegrationTestAccess.ADMIN;
import static com.example.tasks.api.TaskApiIntegrationTestAccess.APP_PASSWORD;
import static com.example.tasks.api.TaskApiIntegrationTestAccess.ASSIGNEE;
import static com.example.tasks.api.TaskApiIntegrationTestAccess.CREATOR;
import static com.example.tasks.api.TaskApiIntegrationTestAccess.JDBC_URL;
import static com.example.tasks.api.TaskApiIntegrationTestAccess.OUTSIDER;
import static com.example.tasks.api.TaskApiIntegrationTestAccess.REPLACEMENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.tasks.domain.Priority;
import com.example.tasks.domain.Task;
import com.example.tasks.domain.TaskStatus;
import com.example.tasks.persistence.TaskQueries.TaskPosition;
import com.example.tasks.persistence.TaskQueries.View;
import com.example.tasks.persistence.TaskSearchRepository.Sort;
import com.example.tasks.persistence.TaskSearchRepository.TaskSearch;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * {@link TaskSearchRepository} against real PostgreSQL as the runtime role {@code task_app}, on
 * the migrated database of the shared integration-test container (T067; FR-009, SC-010).
 *
 * <p>Covers AND-combined filters, inclusive calendar-date ranges in the viewer's zone translated
 * to half-open instants (including daylight-saving days), exclusion of undated tasks from date
 * ranges, the separate no-deadline filter, null-last deadline sorting in both directions with a
 * stable {@code (created_at, id)} tie break, and keyset pages that neither skip nor repeat rows,
 * also when tasks are added between pages.
 */
class TaskSearchRepositoryTest {

    static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    static final Instant BASE = Instant.parse("2026-11-01T08:00:00Z");

    static JdbcTemplate app;
    static TaskSearchRepository repository;

    /** Creation order counter, so created_at ties and orders are explicit in every test. */
    int created;

    @BeforeAll
    static void connect() {
        app = new JdbcTemplate(new DriverManagerDataSource(JDBC_URL, "task_app", APP_PASSWORD));
        repository = new TaskSearchRepository(app);
    }

    @BeforeEach
    void clean() {
        ADMIN.execute("truncate task.task_outbox, task.comment, task.attachment, task.mutation_receipt, "
                + "task.activity_event, task.deadline_request, task.task cascade");
        created = 0;
    }

    // ------------------------------------------------------------------ participation

    @Nested
    class Participation {

        @Test
        void eachViewHoldsOnlyTheViewersOwnTasks() {
            long mine = task(CREATOR, ASSIGNEE, "Delegated").insert();
            long self = task(CREATOR, CREATOR, "Self-assigned").insert();
            long theirs = task(ASSIGNEE, CREATOR, "Assigned to the creator").insert();
            task(REPLACEMENT, ASSIGNEE, "Unrelated").insert();

            assertThat(ids(CREATOR, search(View.CREATED))).containsExactlyInAnyOrder(mine, self);
            assertThat(ids(CREATOR, search(View.ASSIGNED))).containsExactlyInAnyOrder(self, theirs);
            assertThat(ids(OUTSIDER, search(View.CREATED))).isEmpty();
            assertThat(ids(OUTSIDER, search(View.ASSIGNED))).isEmpty();
        }

        @Test
        void filtersNeverWidenTheView() {
            task(REPLACEMENT, ASSIGNEE, "Quarterly report").insert();

            TaskSearch everything = new TaskSearch(View.ASSIGNED, "Quarterly", Set.of(TaskStatus.values()),
                    Set.of(Priority.values()), ASSIGNEE, null, null, false, BERLIN, Sort.DUE_ASC);
            assertThat(ids(OUTSIDER, everything)).as("an assignee filter is not an access grant").isEmpty();
        }

        @Test
        void doneAndCancelledTasksStayDiscoverable() {
            long done = task(CREATOR, ASSIGNEE, "Finished").status("done").insert();
            long cancelled = task(CREATOR, ASSIGNEE, "Dropped").status("cancelled").insert();

            assertThat(ids(ASSIGNEE, search(View.ASSIGNED))).containsExactlyInAnyOrder(done, cancelled);
        }
    }

    // ------------------------------------------------------------------ filters

    @Nested
    class Filters {

        @Test
        void allConditionsAreAndCombined() {
            long match = task(CREATOR, ASSIGNEE, "Quarterly report").priority("high").status("blocked")
                    .due("2026-11-10T10:00:00Z").insert();
            task(CREATOR, ASSIGNEE, "Quarterly report").priority("low").status("blocked").due("2026-11-10T10:00:00Z").insert();
            task(CREATOR, ASSIGNEE, "Quarterly report").priority("high").status("todo").due("2026-11-10T10:00:00Z").insert();
            task(CREATOR, REPLACEMENT, "Quarterly report").priority("high").status("blocked").due("2026-11-10T10:00:00Z").insert();
            task(CREATOR, ASSIGNEE, "Monthly report").priority("high").status("blocked").due("2026-11-10T10:00:00Z").insert();
            task(CREATOR, ASSIGNEE, "Quarterly report").priority("high").status("blocked").due("2026-12-10T10:00:00Z").insert();

            TaskSearch all = new TaskSearch(View.CREATED, "quarterly", Set.of(TaskStatus.BLOCKED), Set.of(Priority.HIGH),
                    ASSIGNEE, LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-30"), false, BERLIN, Sort.DUE_ASC);

            assertThat(ids(CREATOR, all)).containsExactly(match);
        }

        @Test
        void valuesWithinOneFilterAreAlternatives() {
            long todo = task(CREATOR, ASSIGNEE, "A").status("todo").insert();
            long blocked = task(CREATOR, ASSIGNEE, "B").status("blocked").insert();
            task(CREATOR, ASSIGNEE, "C").status("done").insert();
            long high = task(CREATOR, ASSIGNEE, "D").status("in_progress").priority("high").insert();

            assertThat(ids(CREATOR, search(View.CREATED).withStatuses(TaskStatus.TODO, TaskStatus.BLOCKED)))
                    .containsExactlyInAnyOrder(todo, blocked);
            assertThat(ids(CREATOR, search(View.CREATED).withPriorities(Priority.HIGH, Priority.LOW)))
                    .containsExactly(high);
        }

        @Test
        void textSearchIsACaseInsensitiveSubstringOfTitleOrDescription() {
            long inTitle = task(CREATOR, ASSIGNEE, "Prepare the QUARTERLY report").insert();
            long inDescription = task(CREATOR, ASSIGNEE, "Numbers").description("Due before the quarterly review").insert();
            long umlaut = task(CREATOR, ASSIGNEE, "Übersicht für Quartal").insert();
            task(CREATOR, ASSIGNEE, "Monthly report").description("Nothing relevant").insert();

            assertThat(ids(CREATOR, search(View.CREATED).withQuery("Quarterly"))).containsExactlyInAnyOrder(inTitle, inDescription);
            assertThat(ids(CREATOR, search(View.CREATED).withQuery("übersicht"))).containsExactly(umlaut);
        }

        @Test
        void likeWildcardsInTheSearchTextAreLiteral() {
            long percent = task(CREATOR, ASSIGNEE, "Raise by 100% this year").insert();
            task(CREATOR, ASSIGNEE, "Raise by 1000 units").insert();
            long underscore = task(CREATOR, ASSIGNEE, "Rename file_a").insert();
            task(CREATOR, ASSIGNEE, "Rename fileXa").insert();
            long backslash = task(CREATOR, ASSIGNEE, "Path C:\\temp").insert();

            assertThat(ids(CREATOR, search(View.CREATED).withQuery("100%"))).containsExactly(percent);
            assertThat(ids(CREATOR, search(View.CREATED).withQuery("file_a"))).containsExactly(underscore);
            assertThat(ids(CREATOR, search(View.CREATED).withQuery("C:\\temp"))).containsExactly(backslash);
        }

        @Test
        void blankSearchTextIsNoCondition() {
            long a = task(CREATOR, ASSIGNEE, "A").insert();
            assertThat(ids(CREATOR, search(View.CREATED).withQuery("   "))).containsExactly(a);
        }

        @Test
        void noDeadlineFindsOnlyUndatedTasks() {
            long undated = task(CREATOR, ASSIGNEE, "Undated").insert();
            task(CREATOR, ASSIGNEE, "Dated").due("2026-11-10T10:00:00Z").insert();

            assertThat(ids(CREATOR, search(View.CREATED).withNoDeadline())).containsExactly(undated);
        }

        @Test
        void noDeadlineCannotBeCombinedWithADateRange() {
            assertThatThrownBy(() -> new TaskSearch(View.CREATED, null, Set.of(), Set.of(), null,
                    LocalDate.parse("2026-11-01"), null, true, BERLIN, Sort.DUE_ASC))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new TaskSearch(View.CREATED, null, Set.of(), Set.of(), null,
                    LocalDate.parse("2026-11-02"), LocalDate.parse("2026-11-01"), false, BERLIN, Sort.DUE_ASC))
                    .as("an empty range is a contradiction, not an empty result")
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    // ------------------------------------------------------------------ date ranges

    @Nested
    class DateRanges {

        @Test
        void inclusiveDatesBecomeAHalfOpenRangeInTheViewersZone() {
            TaskSearch day = search(View.CREATED).withDates("2026-11-10", "2026-11-10", BERLIN);

            // Berlin is UTC+1 in November.
            assertThat(day.dueFromInclusive()).isEqualTo(Instant.parse("2026-11-09T23:00:00Z"));
            assertThat(day.dueBeforeExclusive()).isEqualTo(Instant.parse("2026-11-10T23:00:00Z"));
        }

        @Test
        void bothEndDaysAreIncludedToTheLastInstant() {
            long startOfDay = task(CREATOR, ASSIGNEE, "00:00 Berlin").due("2026-11-09T23:00:00Z").insert();
            long endOfDay = task(CREATOR, ASSIGNEE, "23:59:59.999999 Berlin").due("2026-11-10T22:59:59.999999Z").insert();
            task(CREATOR, ASSIGNEE, "previous day").due("2026-11-09T22:59:59.999999Z").insert();
            task(CREATOR, ASSIGNEE, "next day").due("2026-11-10T23:00:00Z").insert();
            task(CREATOR, ASSIGNEE, "undated").insert();

            assertThat(ids(CREATOR, search(View.CREATED).withDates("2026-11-10", "2026-11-10", BERLIN)))
                    .containsExactly(startOfDay, endOfDay);
        }

        @Test
        void theSameDatesMeanDifferentInstantsForAnotherViewer() {
            // 03:00 UTC on 11 November is still 10 November in New York.
            long lateEvening = task(CREATOR, ASSIGNEE, "late evening in New York").due("2026-11-11T03:00:00Z").insert();

            assertThat(ids(CREATOR, search(View.CREATED).withDates("2026-11-10", "2026-11-10", BERLIN))).isEmpty();
            assertThat(ids(ASSIGNEE, search(View.ASSIGNED).withDates("2026-11-10", "2026-11-10", NEW_YORK)))
                    .containsExactly(lateEvening);
        }

        @Test
        void daylightSavingDaysAreCoveredExactly() {
            // Berlin springs forward on 29 March 2026 (a 23-hour day) and falls back on 25 October (25 hours).
            TaskSearch spring = search(View.CREATED).withDates("2026-03-29", "2026-03-29", BERLIN);
            assertThat(spring.dueFromInclusive()).isEqualTo(Instant.parse("2026-03-28T23:00:00Z"));
            assertThat(spring.dueBeforeExclusive()).isEqualTo(Instant.parse("2026-03-29T22:00:00Z"));

            TaskSearch autumn = search(View.CREATED).withDates("2026-10-25", "2026-10-25", BERLIN);
            assertThat(autumn.dueFromInclusive()).isEqualTo(Instant.parse("2026-10-24T22:00:00Z"));
            assertThat(autumn.dueBeforeExclusive()).isEqualTo(Instant.parse("2026-10-25T23:00:00Z"));

            long lastHourOfLongDay = task(CREATOR, ASSIGNEE, "23:30 on the 25-hour day").due("2026-10-25T22:30:00Z").insert();
            task(CREATOR, ASSIGNEE, "00:30 the day after").due("2026-10-25T23:30:00Z").insert();
            assertThat(ids(CREATOR, autumn)).containsExactly(lastHourOfLongDay);
        }

        @Test
        void openEndedRangesHaveOneBound() {
            long early = task(CREATOR, ASSIGNEE, "early").due("2026-11-05T12:00:00Z").insert();
            long late = task(CREATOR, ASSIGNEE, "late").due("2026-11-20T12:00:00Z").insert();
            task(CREATOR, ASSIGNEE, "undated").insert();

            assertThat(ids(CREATOR, search(View.CREATED).withDates("2026-11-10", null, BERLIN))).containsExactly(late);
            assertThat(ids(CREATOR, search(View.CREATED).withDates(null, "2026-11-10", BERLIN))).containsExactly(early);
        }
    }

    // ------------------------------------------------------------------ sorting and pages

    @Nested
    class SortingAndPages {

        long undatedFirst;
        long undatedSecond;
        long nov5First;
        long nov5Second;
        long nov1;
        long nov9;

        @BeforeEach
        void mixedDeadlines() {
            undatedFirst = task(CREATOR, ASSIGNEE, "undated, created first").insert();
            nov5First = task(CREATOR, ASSIGNEE, "5 Nov, created second").due("2026-11-05T12:00:00Z").insert();
            nov9 = task(CREATOR, ASSIGNEE, "9 Nov").due("2026-11-09T12:00:00Z").insert();
            undatedSecond = task(CREATOR, ASSIGNEE, "undated, created later").insert();
            nov1 = task(CREATOR, ASSIGNEE, "1 Nov").due("2026-11-01T12:00:00Z").insert();
            nov5Second = task(CREATOR, ASSIGNEE, "5 Nov, created later").due("2026-11-05T12:00:00Z").insert();
        }

        @Test
        void ascendingPutsUndatedTasksLastAndBreaksTiesByCreation() {
            assertThat(ids(CREATOR, search(View.CREATED)))
                    .containsExactly(nov1, nov5First, nov5Second, nov9, undatedFirst, undatedSecond);
        }

        @Test
        void descendingStillPutsUndatedTasksLastAndKeepsCreationOrderForTies() {
            assertThat(ids(CREATOR, search(View.CREATED).sorted(Sort.DUE_DESC)))
                    .containsExactly(nov9, nov5First, nov5Second, nov1, undatedFirst, undatedSecond);
        }

        @Test
        void equalCreationTimesFallBackToTheId() {
            ADMIN.update("update task.task set created_at = ?, version = version + 1", Timestamp.from(BASE));
            assertThat(ids(CREATOR, search(View.CREATED)))
                    .containsExactly(nov1, nov5First, nov5Second, nov9, undatedFirst, undatedSecond);
        }

        @ParameterizedTest
        @EnumSource(Sort.class)
        void everyPageSizeReadsTheSameSequenceWithoutGapsOrRepeats(Sort sort) {
            List<Long> full = ids(CREATOR, search(View.CREATED).sorted(sort));
            assertThat(full).hasSize(6);
            for (int size = 1; size <= 6; size++) {
                assertThat(pageThrough(CREATOR, search(View.CREATED).sorted(sort), size))
                        .as("pages of %d, %s", size, sort).isEqualTo(full);
            }
        }

        @ParameterizedTest
        @EnumSource(Sort.class)
        void tasksAddedBetweenPagesNeverRepeatEarlierRows(Sort sort) {
            TaskSearch all = search(View.CREATED).sorted(sort);
            List<Task> first = repository.search(CREATOR, all, null, 3);

            // A new task sorting before the cursor, one at the cursor's deadline and a new undated one.
            task(CREATOR, ASSIGNEE, "new, earliest").due("2026-10-01T12:00:00Z").insert();
            task(CREATOR, ASSIGNEE, "new, same deadline").due("2026-11-05T12:00:00Z").insert();
            task(CREATOR, ASSIGNEE, "new, undated").insert();

            List<Long> seen = new ArrayList<>(first.stream().map(Task::id).toList());
            TaskPosition after = position(first.getLast());
            List<Task> next;
            while (!(next = repository.search(CREATOR, all, after, 3)).isEmpty()) {
                next.forEach(task -> seen.add(task.id()));
                after = position(next.getLast());
            }
            assertThat(new HashSet<>(seen)).as("no row repeats").hasSameSizeAs(seen);
            assertThat(seen).as("every original row is read").contains(nov1, nov5First, nov5Second, nov9, undatedFirst,
                    undatedSecond);
        }

        @Test
        void filtersAndCursorsCombine() {
            TaskSearch dated = search(View.CREATED).withDates("2026-11-02", null, BERLIN);
            assertThat(pageThrough(CREATOR, dated, 1)).containsExactly(nov5First, nov5Second, nov9);
            assertThat(pageThrough(CREATOR, search(View.CREATED).withNoDeadline(), 1))
                    .containsExactly(undatedFirst, undatedSecond);
        }

        @Test
        void pagesAreBounded() {
            assertThatThrownBy(() -> repository.search(CREATOR, search(View.CREATED), null, 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> repository.search(CREATOR, search(View.CREATED), null, TaskSearchRepository.MAX_FETCH + 1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(repository.search(CREATOR, search(View.CREATED), null, 2)).hasSize(2);
        }
    }

    // ------------------------------------------------------------------ helpers

    static TaskSearch search(View view) {
        return TaskSearch.of(view, BERLIN);
    }

    static List<Long> ids(UUID viewer, TaskSearch search) {
        return repository.search(viewer, search, null, TaskSearchRepository.MAX_FETCH).stream().map(Task::id).toList();
    }

    static List<Long> pageThrough(UUID viewer, TaskSearch search, int size) {
        List<Long> seen = new ArrayList<>();
        TaskPosition after = null;
        for (int guard = 0; guard < 100; guard++) {
            List<Task> page = repository.search(viewer, search, after, size);
            page.forEach(task -> seen.add(task.id()));
            if (page.size() < size) {
                return seen;
            }
            after = position(page.getLast());
        }
        throw new AssertionError("paging did not end");
    }

    static TaskPosition position(Task task) {
        return new TaskPosition(task.deadline() == null ? null : task.deadline().dueAt(), task.createdAt(), task.id());
    }

    TaskBuilder task(UUID creator, UUID assignee, String title) {
        return new TaskBuilder(creator, assignee, title, BASE.plusSeconds(60L * created++));
    }

    /** Inserts a row as the runtime role, satisfying the status-dependent constraints. */
    static final class TaskBuilder {
        final Map<String, Object> columns = new LinkedHashMap<>();

        TaskBuilder(UUID creator, UUID assignee, String title, Instant createdAt) {
            columns.put("creator_id", creator);
            columns.put("assignee_id", assignee);
            columns.put("title", title);
            columns.put("description", "");
            columns.put("priority", "normal");
            columns.put("status", "todo");
            columns.put("created_at", Timestamp.from(createdAt));
            columns.put("updated_at", Timestamp.from(createdAt));
        }

        TaskBuilder description(String text) {
            columns.put("description", text);
            return this;
        }

        TaskBuilder priority(String priority) {
            columns.put("priority", priority);
            return this;
        }

        TaskBuilder status(String status) {
            columns.put("status", status);
            switch (status) {
                case "blocked" -> columns.put("blocked_reason", "Waiting");
                case "cancelled" -> columns.put("cancellation_reason", "No longer needed");
                case "done" -> columns.put("completed_at", columns.get("created_at"));
                default -> {
                }
            }
            return this;
        }

        TaskBuilder due(String instant) {
            columns.put("due_at", Timestamp.from(Instant.parse(instant)));
            columns.put("due_time_zone", "Europe/Berlin");
            return this;
        }

        long insert() {
            String names = String.join(", ", columns.keySet());
            String marks = String.join(", ", columns.keySet().stream().map(c -> "?").toList());
            return app.queryForObject("insert into task.task (" + names + ") values (" + marks + ") returning id",
                    Long.class, columns.values().toArray());
        }
    }
}
