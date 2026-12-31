package com.example.notifications.worker;

import com.example.notifications.delivery.EmailDeliveryResult;
import com.example.notifications.delivery.EmailDeliveryService;
import com.example.notifications.delivery.EmailJob;
import com.example.notifications.persistence.DeliveryOutcome;
import com.example.notifications.persistence.DeliveryWork;
import com.example.notifications.persistence.Notification;
import com.example.notifications.persistence.NotificationRepository;
import com.example.notifications.service.NotificationTypes;
import java.util.Optional;

/** Adapts leased {@code email} work to {@link EmailDeliveryService}, which rechecks everything before sending. */
public class EmailChannelHandler implements DeliveryChannelHandler {

    private final EmailDeliveryService email;
    private final NotificationRepository notifications;

    public EmailChannelHandler(EmailDeliveryService email, NotificationRepository notifications) {
        this.email = email;
        this.notifications = notifications;
    }

    @Override
    public String channel() {
        return "email";
    }

    @Override
    public DeliveryOutcome deliver(DeliveryWork work) {
        Optional<Notification> found = notifications.findById(work.notificationId());
        if (found.isEmpty()) {
            return new DeliveryOutcome.Suppressed("notification_missing");
        }
        Notification notification = found.get();
        Optional<String> type = NotificationTypes.publicType(notification.type());
        if (type.isEmpty()) {
            return new DeliveryOutcome.Suppressed("not_eligible");
        }
        // Claims lease only pending work (or expired leases of it), never unknown work.
        EmailJob job = new EmailJob(work.id(), notification.id(), notification.recipientId(), notification.taskId(),
                type.get(), notification.createdAt(), work.policyEpoch(), "pending", work.attemptCount());
        return switch (email.deliver(job)) {
            case EmailDeliveryResult.Sent sent -> new DeliveryOutcome.Sent(sent.providerReceipt());
            case EmailDeliveryResult.Retry retry -> new DeliveryOutcome.Retry(retry.availableAt(), retry.code());
            case EmailDeliveryResult.Failed failed -> new DeliveryOutcome.Failed(failed.code());
            case EmailDeliveryResult.Unknown unknown -> new DeliveryOutcome.Unknown(unknown.code());
            case EmailDeliveryResult.Suppressed suppressed -> new DeliveryOutcome.Suppressed(suppressed.reason());
        };
    }
}
