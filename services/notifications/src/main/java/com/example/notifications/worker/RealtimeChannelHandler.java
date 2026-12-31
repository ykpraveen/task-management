package com.example.notifications.worker;

import com.example.notifications.delivery.RealtimePublisher;
import com.example.notifications.persistence.DeliveryOutcome;
import com.example.notifications.persistence.DeliveryWork;
import com.example.notifications.persistence.Notification;
import com.example.notifications.persistence.NotificationRepository;
import java.util.Optional;

/** Adapts leased {@code realtime_hint} work to {@link RealtimePublisher}; the signal ID is the work ID. */
public class RealtimeChannelHandler implements DeliveryChannelHandler {

    private final RealtimePublisher publisher;
    private final NotificationRepository notifications;

    public RealtimeChannelHandler(RealtimePublisher publisher, NotificationRepository notifications) {
        this.publisher = publisher;
        this.notifications = notifications;
    }

    @Override
    public String channel() {
        return "realtime_hint";
    }

    @Override
    public DeliveryOutcome deliver(DeliveryWork work) {
        Optional<Notification> found = notifications.findById(work.notificationId());
        if (found.isEmpty()) {
            return new DeliveryOutcome.Suppressed("notification_missing");
        }
        Notification notification = found.get();
        return publisher.publish(work.id(), notification.recipientId(), notification.taskId(),
                notification.createdAt(), work.attemptCount());
    }
}
