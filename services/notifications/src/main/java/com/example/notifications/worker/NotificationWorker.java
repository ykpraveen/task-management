package com.example.notifications.worker;

import com.example.notifications.delivery.Backoff;
import com.example.notifications.persistence.DeliveryOutcome;
import com.example.notifications.persistence.DeliveryWork;
import com.example.notifications.persistence.DeliveryWorkRepository;
import com.example.notifications.service.ConsumeResult;
import com.example.notifications.service.EventRejectedException;
import com.example.notifications.service.NotificationConsumer;
import com.example.notifications.taskapi.ClaimedEvent;
import com.example.notifications.taskapi.ResolvedEvent;
import com.example.notifications.taskapi.StaleClaimException;
import com.example.notifications.taskapi.TaskApiClient;
import com.example.notifications.taskapi.TaskApiUnavailableException;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The durable delivery worker (T093; contracts/delivery.md "Durable task events").
 *
 * <p>Source events: claims up to {@value #BATCH} leased task events, resolves their currently
 * applicable original recipients through the task API, consumes them in one notification
 * transaction and only then acknowledges the source with the per-recipient outcomes. A crash at
 * any point is safe: unacknowledged events are redelivered after their lease, and redelivery
 * replays the stored outcomes without new effects. Invalid envelopes and payload conflicts are
 * reported to the task API with a sanitized failure code (bounded retries and the retained
 * failure are task-owned), never silently acknowledged.
 *
 * <p>Delivery work: leases rows with a persisted claim token for {@link #LEASE}, sends each
 * through its channel's handler and stores the outcome fenced by that token. Retryable failures
 * back off by {@code min(2^(attempt-1) s, 60 s)}; after {@value DeliveryWorkRepository#MAX_ATTEMPTS}
 * attempts the failure is retained. Failed work is sent again only through the operator's
 * explicit safe replay ({@link DeliveryWorkRepository#replay}).
 *
 * <p>Logs carry IDs and sanitized codes only: never task text, tokens or response bodies.
 */
public class NotificationWorker {

    public static final int BATCH = 100;
    public static final Duration LEASE = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(NotificationWorker.class);

    private final TaskApiClient taskApi;
    private final NotificationConsumer consumer;
    private final DeliveryWorkRepository work;
    private final Map<String, DeliveryChannelHandler> handlers;
    private final Clock clock;
    private final String workerId;

    public NotificationWorker(TaskApiClient taskApi, NotificationConsumer consumer, DeliveryWorkRepository work,
            List<DeliveryChannelHandler> handlers, Clock clock, String workerId) {
        this.taskApi = taskApi;
        this.consumer = consumer;
        this.work = work;
        this.clock = clock;
        this.workerId = workerId;
        Map<String, DeliveryChannelHandler> byChannel = new LinkedHashMap<>();
        for (DeliveryChannelHandler handler : handlers) {
            if (byChannel.putIfAbsent(handler.channel(), handler) != null) {
                throw new IllegalStateException("two handlers for channel " + handler.channel());
            }
        }
        this.handlers = Map.copyOf(byChannel);
    }

    public String workerId() {
        return workerId;
    }

    // ------------------------------------------------------------------ source events

    @Scheduled(fixedDelayString = "${notifications.worker.poll-interval:1000}")
    public void pollScheduled() {
        try {
            pollSourceEvents();
        } catch (RuntimeException e) {
            log.warn("event poll failed: {}", e.getClass().getSimpleName());
        }
    }

    /** One claim-consume-acknowledge round; returns the number of events acknowledged. */
    public int pollSourceEvents() {
        List<ClaimedEvent> claimed;
        try {
            claimed = taskApi.claim(workerId, BATCH);
        } catch (TaskApiUnavailableException e) {
            log.warn("outbox claim unavailable");
            return 0;
        }
        int acknowledged = 0;
        for (ClaimedEvent event : claimed) {
            if (process(event)) {
                acknowledged++;
            }
        }
        return acknowledged;
    }

    private boolean process(ClaimedEvent claimed) {
        long eventId = claimed.event().eventId();
        String token = claimed.claimToken();
        try {
            ResolvedEvent resolved = taskApi.resolve(eventId, token);
            ConsumeResult result = consumer.consume(claimed.event(), resolved.recipients());
            taskApi.acknowledge(eventId, token, result.outcomes());
            log.info("event {} acknowledged ({} recipients{})", eventId, result.outcomes().size(),
                    result.replayed() ? ", replayed" : "");
            return true;
        } catch (StaleClaimException e) {
            // Another worker holds the newer lease; it will finish the event.
            log.info("event {} claim is stale", eventId);
        } catch (EventRejectedException e) {
            report(eventId, token, e.reason() == EventRejectedException.Reason.PAYLOAD_CONFLICT
                    ? "payload_conflict" : "invalid_envelope");
        } catch (TaskApiUnavailableException e) {
            // Committed inbox effects stay; the unacknowledged event is redelivered after its lease.
            log.warn("event {} task API unavailable", eventId);
        } catch (DataAccessResourceFailureException e) {
            report(eventId, token, "dependency_unavailable");
        } catch (DataAccessException e) {
            report(eventId, token, "notification_store_failure");
        } catch (RuntimeException e) {
            log.error("event {} failed: {}", eventId, e.getClass().getName());
            report(eventId, token, "consumer_failure");
        }
        return false;
    }

    private void report(long eventId, String token, String code) {
        log.warn("event {} not consumed: {}", eventId, code);
        try {
            taskApi.retry(eventId, token, code);
        } catch (StaleClaimException | TaskApiUnavailableException e) {
            // The lease expires by itself and the event is redelivered.
            log.warn("event {} retry not recorded: {}", eventId, e.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ delivery work

    @Scheduled(fixedDelayString = "${notifications.worker.poll-interval:1000}")
    public void deliverScheduled() {
        try {
            deliverPendingWork();
        } catch (RuntimeException e) {
            log.warn("delivery round failed: {}", e.getClass().getSimpleName());
        }
    }

    /** Leases and attempts one batch of delivery work; returns the number of rows completed. */
    public int deliverPendingWork() {
        if (handlers.isEmpty()) {
            return 0;
        }
        List<DeliveryWork> leased = work.claim(clock.instant(), LEASE, BATCH, handlers.keySet());
        int completed = 0;
        for (DeliveryWork item : leased) {
            DeliveryOutcome outcome = bounded(item, attempt(item));
            if (work.complete(item.id(), item.claimToken(), clock.instant(), outcome)) {
                completed++;
                if (!(outcome instanceof DeliveryOutcome.Sent)) {
                    log.info("delivery work {} ({}) -> {}", item.id(), item.channel(), outcome.getClass().getSimpleName());
                }
            } else {
                log.warn("delivery work {} lease lost before completion", item.id());
            }
        }
        return completed;
    }

    private DeliveryOutcome attempt(DeliveryWork item) {
        try {
            return handlers.get(item.channel()).deliver(item);
        } catch (RuntimeException e) {
            log.warn("delivery work {} handler failed: {}", item.id(), e.getClass().getSimpleName());
            return new DeliveryOutcome.Retry(clock.instant().plus(Backoff.after(item.attemptCount())), "handler_failure");
        }
    }

    /** Retries never outlive the attempt budget: the last failure is retained instead. */
    private static DeliveryOutcome bounded(DeliveryWork item, DeliveryOutcome outcome) {
        if (outcome instanceof DeliveryOutcome.Retry retry && item.attemptCount() >= DeliveryWorkRepository.MAX_ATTEMPTS) {
            return new DeliveryOutcome.Failed(retry.code());
        }
        return outcome;
    }
}
