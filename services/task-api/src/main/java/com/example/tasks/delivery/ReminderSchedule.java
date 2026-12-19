package com.example.tasks.delivery;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs {@link ReminderScheduler#evaluate()} every 30 seconds (contracts/delivery.md: at least
 * every 30 seconds) in its own transaction. Concurrent instances serialize on the task row locks
 * and the unique reminder identity, so running several is safe. Failures are logged without task
 * data and retried on the next run.
 */
@Component
@Profile("!migrate")
@ConditionalOnProperty(name = "tasks.reminders.enabled", havingValue = "true", matchIfMissing = true)
public class ReminderSchedule {

    private static final Logger LOG = LoggerFactory.getLogger(ReminderSchedule.class);

    private final ReminderScheduler scheduler;

    public ReminderSchedule(ReminderScheduler scheduler) {
        this.scheduler = scheduler;
    }

    @Scheduled(initialDelayString = "${tasks.reminders.initial-delay:PT10S}",
            fixedDelayString = "${tasks.reminders.interval:PT30S}")
    public void run() {
        try {
            int created = scheduler.evaluate().size();
            if (created > 0) {
                LOG.info("reminder evaluation created {} events", created);
            }
        } catch (RuntimeException e) {
            LOG.warn("reminder evaluation failed: {}", e.getClass().getSimpleName());
        }
    }
}
