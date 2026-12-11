package com.example.tasks.persistence;

import static com.example.tasks.persistence.JdbcTaskRepository.timestamp;

import com.example.tasks.domain.Priority;
import com.example.tasks.domain.Task;
import com.example.tasks.domain.TaskStatus;
import com.example.tasks.persistence.TaskQueries.TaskPosition;
import com.example.tasks.persistence.TaskQueries.View;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Personal task-list search (FR-009, data-model.md): the caller's assigned or created tasks with
 * allowlisted, AND-combined filters, sorted by deadline with undated tasks last in either
 * direction and a stable {@code (created_at, id)} tie break, read in bounded keyset pages.
 *
 * <p>Every query is restricted to the viewer's own participation; no filter value can widen it.
 * Values are always bound parameters; only fixed, allowlisted SQL fragments are concatenated.
 */
@Repository
public class TaskSearchRepository {

    /** The largest page a caller may read: the API maximum plus one row to detect a next page. */
    public static final int MAX_FETCH = 101;

    private final JdbcTemplate jdbc;

    public TaskSearchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Up to {@code limit} tasks strictly after {@code after} (null = first page) in the search's
     * sort order. A cursor position must come from a page of the same search.
     */
    public List<Task> search(UUID viewer, TaskSearch search, TaskPosition after, int limit) {
        Objects.requireNonNull(viewer, "viewer");
        Objects.requireNonNull(search, "search");
        if (limit < 1 || limit > MAX_FETCH) {
            throw new IllegalArgumentException("limit must be 1.." + MAX_FETCH);
        }

        StringBuilder sql = new StringBuilder("select ").append(JdbcTaskRepository.COLUMNS).append(" from task.task where ");
        List<Object> args = new ArrayList<>();
        sql.append(search.view() == View.ASSIGNED ? "assignee_id = ?" : "creator_id = ?");
        args.add(viewer);

        if (search.query() != null) {
            String pattern = "%" + escapeLike(search.query()) + "%";
            sql.append(" and (title ilike ? escape '\\' or description ilike ? escape '\\')");
            args.add(pattern);
            args.add(pattern);
        }
        if (!search.statuses().isEmpty()) {
            sql.append(" and status in (").append(placeholders(search.statuses().size())).append(')');
            search.statuses().stream().map(TaskStatus::wireValue).sorted().forEach(args::add);
        }
        if (!search.priorities().isEmpty()) {
            sql.append(" and priority in (").append(placeholders(search.priorities().size())).append(')');
            search.priorities().stream().map(Priority::wireValue).sorted().forEach(args::add);
        }
        if (search.assigneeId() != null) {
            sql.append(" and assignee_id = ?");
            args.add(search.assigneeId());
        }
        if (search.noDeadline()) {
            sql.append(" and due_at is null");
        }
        // A date range only matches dated tasks: comparisons with a null due_at are never true.
        if (search.dueFromInclusive() != null) {
            sql.append(" and due_at >= ?");
            args.add(timestamp(search.dueFromInclusive()));
        }
        if (search.dueBeforeExclusive() != null) {
            sql.append(" and due_at < ?");
            args.add(timestamp(search.dueBeforeExclusive()));
        }

        boolean descending = search.sort() == Sort.DUE_DESC;
        if (after != null) {
            keysetAfter(sql, args, after, descending);
        }
        sql.append(" order by due_at is null, due_at ").append(descending ? "desc" : "asc")
                .append(", created_at, id limit ?");
        args.add(limit);
        return jdbc.query(sql.toString(), JdbcTaskRepository::map, args.toArray());
    }

    /**
     * Rows after a position in {@code (due_at is null, due_at asc|desc, created_at, id)} order.
     * The mixed direction rules out a single row comparison, so the predicate is spelled out.
     */
    private static void keysetAfter(StringBuilder sql, List<Object> args, TaskPosition after, boolean descending) {
        if (after.dueAt() == null) {
            sql.append(" and due_at is null and (created_at, id) > (?, ?)");
            args.add(timestamp(after.createdAt()));
            args.add(after.id());
            return;
        }
        sql.append(" and (due_at is null or due_at ").append(descending ? "<" : ">")
                .append(" ? or (due_at = ? and (created_at, id) > (?, ?)))");
        args.add(timestamp(after.dueAt()));
        args.add(timestamp(after.dueAt()));
        args.add(timestamp(after.createdAt()));
        args.add(after.id());
    }

    /** Matches the text literally: {@code %}, {@code _} and the escape character lose their meaning. */
    static String escapeLike(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    public enum Sort { DUE_ASC, DUE_DESC }

    /**
     * One validated search. Dates are inclusive calendar dates in the viewer's zone; they are
     * translated to a half-open instant range {@code [start of dueFrom, start of the day after dueTo)},
     * so a day shortened or lengthened by daylight saving is still covered exactly.
     *
     * @param query trimmed free text, or null for none
     * @param noDeadline only undated tasks; never combined with a date range
     */
    public record TaskSearch(
            View view,
            String query,
            Set<TaskStatus> statuses,
            Set<Priority> priorities,
            UUID assigneeId,
            LocalDate dueFrom,
            LocalDate dueTo,
            boolean noDeadline,
            ZoneId viewerZone,
            Sort sort) {

        public TaskSearch {
            Objects.requireNonNull(view, "view");
            Objects.requireNonNull(viewerZone, "viewerZone");
            statuses = statuses == null ? Set.of() : Set.copyOf(statuses);
            priorities = priorities == null ? Set.of() : Set.copyOf(priorities);
            sort = sort == null ? Sort.DUE_ASC : sort;
            if (query != null && query.isBlank()) {
                query = null;
            }
            if (noDeadline && (dueFrom != null || dueTo != null)) {
                throw new IllegalArgumentException("noDeadline excludes a date range");
            }
            if (dueFrom != null && dueTo != null && dueTo.isBefore(dueFrom)) {
                throw new IllegalArgumentException("dueTo is before dueFrom");
            }
        }

        /** The first search of a view: no filters, earliest deadline first. */
        public static TaskSearch of(View view, ZoneId viewerZone) {
            return new TaskSearch(view, null, Set.of(), Set.of(), null, null, null, false, viewerZone, Sort.DUE_ASC);
        }

        public TaskSearch withQuery(String text) {
            return new TaskSearch(view, text == null ? null : text.strip(), statuses, priorities, assigneeId, dueFrom, dueTo,
                    noDeadline, viewerZone, sort);
        }

        public TaskSearch withStatuses(TaskStatus... values) {
            return new TaskSearch(view, query, Set.of(values), priorities, assigneeId, dueFrom, dueTo, noDeadline, viewerZone,
                    sort);
        }

        public TaskSearch withPriorities(Priority... values) {
            return new TaskSearch(view, query, statuses, Set.of(values), assigneeId, dueFrom, dueTo, noDeadline, viewerZone,
                    sort);
        }

        public TaskSearch withAssignee(UUID assignee) {
            return new TaskSearch(view, query, statuses, priorities, assignee, dueFrom, dueTo, noDeadline, viewerZone, sort);
        }

        /** Inclusive ISO dates ({@code null} for an open end), read in {@code zone}. */
        public TaskSearch withDates(String from, String to, ZoneId zone) {
            return new TaskSearch(view, query, statuses, priorities, assigneeId, from == null ? null : LocalDate.parse(from),
                    to == null ? null : LocalDate.parse(to), false, zone, sort);
        }

        public TaskSearch withNoDeadline() {
            return new TaskSearch(view, query, statuses, priorities, assigneeId, null, null, true, viewerZone, sort);
        }

        public TaskSearch sorted(Sort order) {
            return new TaskSearch(view, query, statuses, priorities, assigneeId, dueFrom, dueTo, noDeadline, viewerZone, order);
        }

        public Instant dueFromInclusive() {
            return dueFrom == null ? null : dueFrom.atStartOfDay(viewerZone).toInstant();
        }

        public Instant dueBeforeExclusive() {
            return dueTo == null ? null : dueTo.plusDays(1).atStartOfDay(viewerZone).toInstant();
        }

        /**
         * A canonical text of every condition, for binding cursors to the search that issued
         * them; the free text is included so a cursor cannot be replayed under another query.
         */
        public String fingerprint() {
            return String.join("|", view.name(), query == null ? "" : query,
                    String.join(",", statuses.stream().map(TaskStatus::wireValue).sorted().toList()),
                    String.join(",", priorities.stream().map(Priority::wireValue).sorted().toList()),
                    assigneeId == null ? "" : assigneeId.toString(),
                    dueFrom == null ? "" : dueFrom.toString(), dueTo == null ? "" : dueTo.toString(),
                    Boolean.toString(noDeadline), viewerZone.getId(), sort.name());
        }
    }

    /** Orders tasks exactly as {@link #search} does; for callers and tests that compare pages. */
    public static Comparator<Task> order(Sort sort) {
        Comparator<Instant> due = sort == Sort.DUE_DESC ? Comparator.reverseOrder() : Comparator.naturalOrder();
        return Comparator.<Task, Boolean>comparing(task -> task.deadline() == null)
                .thenComparing(task -> task.deadline() == null ? null : task.deadline().dueAt(),
                        Comparator.nullsLast(due))
                .thenComparing(Task::createdAt)
                .thenComparing(Task::id);
    }
}
