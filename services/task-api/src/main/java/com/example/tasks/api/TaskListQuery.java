package com.example.tasks.api;

import com.example.tasks.domain.Priority;
import com.example.tasks.domain.Task;
import com.example.tasks.domain.TaskStatus;
import com.example.tasks.operations.ApiException;
import com.example.tasks.operations.ProblemCode;
import com.example.tasks.persistence.TaskQueries.TaskPosition;
import com.example.tasks.persistence.TaskQueries.View;
import com.example.tasks.persistence.TaskSearchRepository.Sort;
import com.example.tasks.persistence.TaskSearchRepository.TaskSearch;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * A validated {@code GET /api/v1/tasks} request (contracts/http-api.md, FR-009): the participant
 * view, allowlisted AND-combined filters, the sort, the page size and the keyset position.
 *
 * <p>Unknown, repeated single-valued and contradictory parameters are rejected with 422 rather than
 * ignored; {@code noDeadline=true} is mutually exclusive with {@code dueFrom}/{@code dueTo}. The page
 * size defaults to 25 and may not exceed 100.
 *
 * <p>Cursors are opaque and bound to the whole search: their scope is a SHA-256 digest of the
 * search's {@linkplain TaskSearch#fingerprint() fingerprint}, so a cursor replayed under any other
 * view, filter, free text, zone or sort is 422, and the free text never appears in a cursor. A
 * cursor only names a position inside the caller's own participation, so a tampered cursor can
 * at worst skip rows the caller could already read.
 */
public record TaskListQuery(TaskSearch search, TaskPosition after, int limit) {

    public static final int DEFAULT_LIMIT = RequestValues.DEFAULT_LIMIT;
    public static final int MAX_LIMIT = RequestValues.MAX_LIMIT;
    public static final int QUERY_MAX = 200;

    static final Set<String> PARAMETERS = Set.of("view", "query", "status", "priority", "assigneeId", "dueFrom",
            "dueTo", "noDeadline", "sort", "limit", "cursor");
    /** Parameters that may repeat; every other one must appear at most once. */
    static final Set<String> MULTI_VALUED = Set.of("status", "priority");

    private static final DateTimeFormatter ISO_DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd")
            .withResolverStyle(ResolverStyle.STRICT);
    /** Zone used when no date filter is present: the zone then has no effect on the result. */
    private static final ZoneId NO_DATE_ZONE = ZoneOffset.UTC;

    public TaskListQuery {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be 1.." + MAX_LIMIT);
        }
    }

    /**
     * Validates raw query parameters.
     *
     * @param parameters the servlet parameter map: each name with all of its values
     * @param viewerZone the caller's selected zone; read only when a date filter is present
     * @throws ApiException 422 for any unknown, repeated, malformed or conflicting parameter
     */
    public static TaskListQuery parse(Map<String, String[]> parameters, Supplier<ZoneId> viewerZone) {
        for (Map.Entry<String, String[]> entry : parameters.entrySet()) {
            if (!PARAMETERS.contains(entry.getKey())) {
                throw new ApiException(ProblemCode.VALIDATION_FAILED, "The request uses a list parameter that is not supported.");
            }
            if (entry.getValue().length > 1 && !MULTI_VALUED.contains(entry.getKey())) {
                throw ApiException.validation(entry.getKey(), "REPEATED_PARAMETER", "Give this parameter at most once.");
            }
        }

        List<ApiException.FieldError> errors = new ArrayList<>();
        View view = switch (single(parameters, "view") == null ? "" : single(parameters, "view")) {
            case "assigned" -> View.ASSIGNED;
            case "created" -> View.CREATED;
            default -> {
                errors.add(new ApiException.FieldError("view", "INVALID_VIEW", "Choose the assigned or created view."));
                yield null;
            }
        };

        String query = single(parameters, "query");
        if (query != null) {
            query = query.strip();
            if (query.isEmpty() || query.codePointCount(0, query.length()) > QUERY_MAX) {
                errors.add(new ApiException.FieldError("query", "INVALID_QUERY",
                        "Search text must be 1 to " + QUERY_MAX + " characters."));
                query = null;
            }
        }

        Set<TaskStatus> statuses = EnumSet.noneOf(TaskStatus.class);
        for (String value : values(parameters, "status")) {
            TaskStatus status = TaskStatus.fromWire(value);
            if (status == null) {
                errors.add(new ApiException.FieldError("status", "INVALID_STATUS",
                        "Choose To do, In progress, Blocked, Done or Cancelled."));
                break;
            }
            statuses.add(status);
        }

        Set<Priority> priorities = EnumSet.noneOf(Priority.class);
        for (String value : values(parameters, "priority")) {
            Priority priority = Priority.fromWire(value);
            if (priority == null) {
                errors.add(new ApiException.FieldError("priority", "INVALID_PRIORITY", "Choose Low, Normal or High."));
                break;
            }
            priorities.add(priority);
        }

        UUID assignee = null;
        String assigneeText = single(parameters, "assigneeId");
        if (assigneeText != null) {
            assignee = canonicalUuid(assigneeText);
            if (assignee == null) {
                errors.add(new ApiException.FieldError("assigneeId", "INVALID_USER_ID", "Choose a person from the list."));
            }
        }

        LocalDate dueFrom = date(parameters, "dueFrom", errors);
        LocalDate dueTo = date(parameters, "dueTo", errors);
        boolean noDeadline = false;
        String noDeadlineText = single(parameters, "noDeadline");
        if (noDeadlineText != null) {
            switch (noDeadlineText) {
                case "true" -> noDeadline = true;
                case "false" -> noDeadline = false;
                default -> errors.add(new ApiException.FieldError("noDeadline", "INVALID_BOOLEAN", "Must be true or false."));
            }
        }
        if (noDeadline && (dueFrom != null || dueTo != null)) {
            errors.add(new ApiException.FieldError("noDeadline", "CONFLICTING_FILTERS",
                    "Choose either tasks without a deadline or a deadline range, not both."));
        } else if (dueFrom != null && dueTo != null && dueTo.isBefore(dueFrom)) {
            errors.add(new ApiException.FieldError("dueTo", "INVALID_DATE_RANGE", "The end date must not be before the start date."));
        }

        Sort sort = switch (single(parameters, "sort") == null ? "dueAsc" : single(parameters, "sort")) {
            case "dueAsc" -> Sort.DUE_ASC;
            case "dueDesc" -> Sort.DUE_DESC;
            default -> {
                errors.add(new ApiException.FieldError("sort", "UNSUPPORTED_SORT", "This sort order is not supported."));
                yield null;
            }
        };

        int limit = DEFAULT_LIMIT;
        try {
            limit = RequestValues.limit(single(parameters, "limit"));
        } catch (ApiException e) {
            errors.addAll(e.fieldErrors());
        }

        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }

        ZoneId zone = dueFrom != null || dueTo != null ? viewerZone.get() : NO_DATE_ZONE;
        TaskSearch search = new TaskSearch(view, query, statuses, priorities, assignee, dueFrom, dueTo, noDeadline, zone,
                sort);
        String cursor = single(parameters, "cursor");
        return new TaskListQuery(search, cursor == null ? null : position(cursor, scope(search)), limit);
    }

    /** The cursor for the page after {@code last}, bound to this query's search. */
    public String nextCursor(Task last) {
        return RequestValues.cursor(scope(search), last.deadline() == null ? "" : last.deadline().dueAt().toString(),
                last.createdAt().toString(), last.id().toString());
    }

    /** A digest of the search's conditions; the free text is included but never readable. */
    static String scope(TaskSearch search) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(search.fingerprint().getBytes(StandardCharsets.UTF_8));
            return "tasks:" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static TaskPosition position(String cursor, String scope) {
        List<String> parts = RequestValues.cursorParts(cursor, scope, 3);
        try {
            long id = RequestValues.id(parts.get(2), "cursor");
            return new TaskPosition(parts.get(0).isEmpty() ? null : Instant.parse(parts.get(0)), Instant.parse(parts.get(1)),
                    id);
        } catch (RuntimeException e) {
            throw ApiException.validation("cursor", "INVALID_CURSOR", "The page cursor is invalid. Load the first page again.");
        }
    }

    private static String single(Map<String, String[]> parameters, String name) {
        String[] values = parameters.get(name);
        return values == null || values.length == 0 ? null : values[0];
    }

    private static String[] values(Map<String, String[]> parameters, String name) {
        String[] values = parameters.get(name);
        return values == null ? new String[0] : values;
    }

    private static LocalDate date(Map<String, String[]> parameters, String name, List<ApiException.FieldError> errors) {
        String text = single(parameters, name);
        if (text == null) {
            return null;
        }
        try {
            return LocalDate.parse(text, ISO_DATE);
        } catch (DateTimeParseException e) {
            errors.add(new ApiException.FieldError(name, "INVALID_DATE", "Enter a date as YYYY-MM-DD."));
            return null;
        }
    }

    private static UUID canonicalUuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            return id.toString().equalsIgnoreCase(value) ? id : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
