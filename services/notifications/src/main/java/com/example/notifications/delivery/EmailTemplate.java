package com.example.notifications.delivery;

/**
 * Generic email templates (contracts/delivery.md "Email"): a fixed prompt and a sign-in link,
 * never a task title, description, filename, comment or reason. Only these notification types (the public NotificationType values) email.
 */
public enum EmailTemplate {
    ASSIGNED("assigned"),
    REASSIGNED("reassigned"),
    DEADLINE_REQUEST_SUBMITTED("deadline_request_submitted"),
    DEADLINE_REQUEST_APPROVED("deadline_request_approved"),
    DEADLINE_REQUEST_DECLINED("deadline_request_declined"),
    DUE_SOON("due_soon"),
    OVERDUE("overdue");

    private final String notificationType;

    EmailTemplate(String notificationType) {
        this.notificationType = notificationType;
    }

    public String notificationType() {
        return notificationType;
    }
}
