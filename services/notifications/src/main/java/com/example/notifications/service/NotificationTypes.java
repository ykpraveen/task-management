package com.example.notifications.service;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The closed set of v1 task event types (contracts/delivery.md "Durable task events") and their
 * public, generic {@code NotificationType} (services/notifications/openapi/http-api.yaml). Inbox rows
 * keep the source event type; reads and email map it with {@link #publicType(String)}.
 */
public final class NotificationTypes {

    public static final String DUE_SOON = "due_soon";
    public static final String OVERDUE = "overdue";

    /** Reminder event types; their envelope carries a reminder of the same type. */
    public static final Set<String> REMINDER_TYPES = Set.of(DUE_SOON, OVERDUE);

    private static final Map<String, String> PUBLIC_TYPES = Map.ofEntries(
            Map.entry("task_assigned", "assigned"),
            Map.entry("task_reassigned", "reassigned"),
            Map.entry("comment_added", "comment_added"),
            Map.entry("attachment_added", "file_added"),
            Map.entry("deadline_changed", "deadline_changed"),
            Map.entry("deadline_removed", "deadline_removed"),
            Map.entry("status_changed", "status_changed"),
            Map.entry("task_completed", "status_changed"),
            Map.entry("task_blocked", "blocked"),
            Map.entry("task_cancelled", "cancelled"),
            Map.entry("task_reopened", "reopened"),
            Map.entry("deadline_request_submitted", "deadline_request_submitted"),
            Map.entry("deadline_request_approved", "deadline_request_approved"),
            Map.entry("deadline_request_declined", "deadline_request_declined"),
            Map.entry("deadline_request_withdrawn", "deadline_request_withdrawn"),
            Map.entry("deadline_request_superseded", "deadline_request_superseded"),
            Map.entry(DUE_SOON, DUE_SOON),
            Map.entry(OVERDUE, OVERDUE));

    private NotificationTypes() {
    }

    public static boolean isKnownEventType(String eventType) {
        return eventType != null && PUBLIC_TYPES.containsKey(eventType);
    }

    /** The public NotificationType for a stored event type; empty for an unknown type. */
    public static Optional<String> publicType(String eventType) {
        return Optional.ofNullable(eventType == null ? null : PUBLIC_TYPES.get(eventType));
    }
}
