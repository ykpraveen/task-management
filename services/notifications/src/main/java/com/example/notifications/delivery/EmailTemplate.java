package com.example.notifications.delivery;

/**
 * Generic email templates (contracts/delivery.md "Email"): a fixed prompt and a sign-in link,
 * never a task title, description, filename, comment or reason. Only these notification types (the public NotificationType values) email.
 */
public enum EmailTemplate {
    ASSIGNED("assigned", "A task was assigned to you", "A task has been assigned to you."),
    REASSIGNED("reassigned", "A task was reassigned to you", "A task has been reassigned to you."),
    DEADLINE_REQUEST_SUBMITTED("deadline_request_submitted", "A deadline change was requested",
            "Someone asked to change the deadline of a task you created."),
    DEADLINE_REQUEST_APPROVED("deadline_request_approved", "Your deadline request was approved",
            "Your request to change a task deadline was approved."),
    DEADLINE_REQUEST_DECLINED("deadline_request_declined", "Your deadline request was declined",
            "Your request to change a task deadline was declined."),
    DUE_SOON("due_soon", "A task is due soon", "A task assigned to you is due within 24 hours."),
    OVERDUE("overdue", "A task is overdue", "A task you are part of is past its deadline.");

    private final String notificationType;
    private final String subject;
    private final String prompt;

    EmailTemplate(String notificationType, String subject, String prompt) {
        this.notificationType = notificationType;
        this.subject = subject;
        this.prompt = prompt;
    }

    public String notificationType() {
        return notificationType;
    }

    /** Fixed subject line; contains no task data. */
    public String subject() {
        return subject;
    }

    /** Plain-text body around the authenticated link; contains no task data. */
    public String body(java.net.URI link) {
        return prompt + "\n\nSign in to see the details (you need current access to the task):\n" + link + "\n";
    }
}
