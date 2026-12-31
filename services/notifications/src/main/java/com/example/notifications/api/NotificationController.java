package com.example.notifications.api;

import com.example.notifications.operations.ApiException;
import com.example.notifications.persistence.Notification;
import com.example.notifications.persistence.NotificationRepository;
import com.example.notifications.persistence.NotificationRepository.Position;
import com.example.notifications.persistence.NotificationRepository.TaskUnread;
import com.example.notifications.security.CurrentUser;
import com.example.notifications.service.NotificationTypes;
import com.example.notifications.taskapi.AccessCheck;
import com.example.notifications.taskapi.TaskApiClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The public inbox (T094; contracts/http-api.md "Notifications API"). Every entry and count is
 * filtered by the caller's current task access through the task-owned authorization check, in
 * batches of at most {@value TaskApiClient#MAX_BATCH} pairs; when that check is unavailable the
 * request fails closed with 503 ({@code TaskApiUnavailableException}) and serves nothing. Entries
 * never carry task text, pages carry no totals, and cursors only ever point at an entry the
 * caller was shown.
 */
@RestController
@Profile("!migrate")
@RequestMapping("/api/v1/notifications")
public class NotificationController {

    /** Raw rows scanned per authorization batch while filling a page. */
    static final int SCAN_BATCH = TaskApiClient.MAX_BATCH;
    /** Upper bound on authorization batches for one page; beyond it the listing ends. */
    static final int MAX_SCAN_BATCHES = 20;

    private static final Pattern ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private final NotificationRepository notifications;
    private final TaskApiClient taskApi;
    private final Clock clock;

    public NotificationController(NotificationRepository notifications, TaskApiClient taskApi, Clock clock) {
        this.notifications = notifications;
        this.taskApi = taskApi;
        this.clock = clock;
    }

    public record NotificationDto(String id, String type, String taskId, Instant createdAt, Instant readAt) {
    }

    public record NotificationPage(List<NotificationDto> items, String nextCursor) {
    }

    public record UnreadCount(long count) {
    }

    // ------------------------------------------------------------------ list

    @GetMapping
    public NotificationPage list(@RequestParam(defaultValue = "false") boolean unreadOnly,
            @RequestParam(required = false) String limit, @RequestParam(required = false) String cursor) {
        UUID me = CurrentUser.require().id();
        int pageSize = limit(limit);
        String scope = unreadOnly ? "unread" : "all";
        Position after = cursor == null ? null : decodeCursor(cursor, scope);

        List<NotificationDto> items = new ArrayList<>();
        Notification lastShown = null;
        boolean more = false;
        for (int batch = 0; batch < MAX_SCAN_BATCHES && items.size() < pageSize; batch++) {
            List<Notification> rows = notifications.page(me, unreadOnly, after, SCAN_BATCH);
            Set<Long> allowed = allowedTasks(me, rows);
            for (int i = 0; i < rows.size(); i++) {
                Notification row = rows.get(i);
                Optional<NotificationDto> dto = allowed.contains(row.taskId()) ? dto(row) : Optional.empty();
                if (dto.isEmpty()) {
                    continue;
                }
                if (items.size() == pageSize) {
                    more = true;
                    break;
                }
                items.add(dto.get());
                lastShown = row;
            }
            if (more || rows.size() < SCAN_BATCH) {
                break;
            }
            Notification lastScanned = rows.getLast();
            after = new Position(lastScanned.createdAt(), lastScanned.id());
            if (items.size() == pageSize) {
                // The page is full exactly at a batch boundary: more may follow.
                more = true;
            }
        }
        String next = more && lastShown != null ? encodeCursor(scope, lastShown) : null;
        return new NotificationPage(items, next);
    }

    // ------------------------------------------------------------------ unread count

    @GetMapping("/unread-count")
    public UnreadCount unreadCount() {
        UUID me = CurrentUser.require().id();
        long count = 0;
        long afterTask = 0;
        while (true) {
            List<TaskUnread> tasks = notifications.unreadByTask(me, afterTask, TaskApiClient.MAX_BATCH);
            if (tasks.isEmpty()) {
                break;
            }
            Set<AccessCheck> allowed = taskApi.checkAccess(
                    tasks.stream().map(t -> new AccessCheck(t.taskId(), me)).toList());
            for (TaskUnread task : tasks) {
                if (allowed.contains(new AccessCheck(task.taskId(), me))) {
                    count += task.count();
                }
            }
            if (tasks.size() < TaskApiClient.MAX_BATCH) {
                break;
            }
            afterTask = tasks.getLast().taskId();
        }
        return new UnreadCount(count);
    }

    // ------------------------------------------------------------------ read state

    @PostMapping("/{id}/read")
    public NotificationDto markRead(@PathVariable String id, @RequestHeader("Idempotency-Key") String idempotencyKey) {
        UUID me = CurrentUser.require().id();
        requireUuid(idempotencyKey);
        long notificationId = id(id);
        Notification entry = notifications.find(me, notificationId).orElseThrow(ApiException::notFound);
        AccessCheck check = new AccessCheck(entry.taskId(), me);
        if (!taskApi.checkAccess(List.of(check)).contains(check)) {
            throw ApiException.notFound();
        }
        // The first read time is kept, so replays (with any key) answer the same entry.
        notifications.markRead(me, notificationId, clock.instant());
        Notification read = notifications.find(me, notificationId).orElseThrow(ApiException::notFound);
        return dto(read).orElseThrow(ApiException::notFound);
    }

    // ------------------------------------------------------------------ helpers

    private Set<Long> allowedTasks(UUID me, List<Notification> rows) {
        if (rows.isEmpty()) {
            return Set.of();
        }
        Set<AccessCheck> checks = new LinkedHashSet<>();
        rows.forEach(row -> checks.add(new AccessCheck(row.taskId(), me)));
        Set<Long> allowed = new java.util.HashSet<>();
        for (AccessCheck check : taskApi.checkAccess(checks)) {
            allowed.add(check.taskId());
        }
        return allowed;
    }

    private static Optional<NotificationDto> dto(Notification row) {
        return NotificationTypes.publicType(row.type()).map(type -> new NotificationDto(Long.toString(row.id()), type,
                Long.toString(row.taskId()), row.createdAt(), row.readAt()));
    }

    private static int limit(String value) {
        if (value == null) {
            return 25;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed >= 1 && parsed <= 100) {
                return parsed;
            }
        } catch (NumberFormatException e) {
            // fall through
        }
        throw ApiException.validation("limit", "OUT_OF_RANGE", "Limit must be between 1 and 100.");
    }

    private static long id(String value) {
        if (value != null && ID.matcher(value).matches()) {
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                // above the bigint maximum
            }
        }
        throw ApiException.validation("id", "INVALID_ID", "The notification ID is invalid.");
    }

    private static void requireUuid(String value) {
        try {
            if (value != null && UUID.fromString(value).toString().equalsIgnoreCase(value)) {
                return;
            }
        } catch (IllegalArgumentException e) {
            // fall through
        }
        throw ApiException.validation("Idempotency-Key", "INVALID", "Idempotency-Key must be a UUID.");
    }

    /** Opaque keyset cursor bound to the list scope; it names only an entry the caller was shown. */
    private static String encodeCursor(String scope, Notification lastShown) {
        Instant at = lastShown.createdAt();
        String raw = scope + ":" + at.getEpochSecond() + ":" + at.getNano() + ":" + lastShown.id();
        return ENCODER.encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static Position decodeCursor(String cursor, String scope) {
        try {
            if (cursor.length() <= 2048) {
                String[] parts = new String(DECODER.decode(cursor), StandardCharsets.UTF_8).split(":", -1);
                if (parts.length == 4 && parts[0].equals(scope) && ID.matcher(parts[3]).matches()) {
                    return new Position(Instant.ofEpochSecond(Long.parseLong(parts[1]), Long.parseLong(parts[2])),
                            Long.parseLong(parts[3]));
                }
            }
        } catch (RuntimeException e) {
            // fall through
        }
        throw ApiException.validation("cursor", "INVALID_CURSOR", "The page cursor is invalid. Load the first page again.");
    }
}
