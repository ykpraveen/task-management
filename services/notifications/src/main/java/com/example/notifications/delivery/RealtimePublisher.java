package com.example.notifications.delivery;

import com.example.notifications.persistence.DeliveryOutcome;
import com.example.notifications.security.ActiveUserDirectory;
import com.example.notifications.taskapi.AccessCheck;
import com.example.notifications.taskapi.TaskApiClient;
import com.example.notifications.taskapi.TaskApiUnavailableException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Server-only Realtime Broadcast publisher (contracts/delivery.md, "Supabase Realtime private
 * Broadcast").
 *
 * <p>Sends one generic {@code inbox.changed} hint to the private {@code user:{uuid}} topic through
 * the Supabase gateway's internal {@code /realtime/v1/api/broadcast} route. The payload carries
 * only the stable {@code signalId} (the DeliveryWork ID as a decimal string) and
 * {@code occurredAt}: no task ID, title, count or other private content. {@code private:true} is
 * set on every message.
 *
 * <p>The credential is the Supabase secret API key, sent only in the {@code apikey} header; the
 * gateway checks it and swaps it for the service-role JWT, so the opaque key never reaches
 * Realtime itself. It is never logged, never put in an exception message and never shown by
 * {@link #toString()}. Recipient activity and current task access are checked again immediately
 * before each publish.
 *
 * <p>Acceptance means "submitted", not "received". Failed or ambiguous calls are retried with the
 * same {@code signalId}; a duplicate hint only makes the browser refetch its own inbox.
 */
public class RealtimePublisher {

    /** The gateway route; Realtime's own {@code /api/broadcast} must never be called directly. */
    public static final String GATEWAY_BROADCAST_PATH = "/realtime/v1/api/broadcast";
    public static final String EVENT = "inbox.changed";
    static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(RealtimePublisher.class);

    private final URI broadcastUrl;
    private final String secretKey;
    private final ActiveUserDirectory directory;
    private final TaskApiClient taskApi;
    private final HttpClient http;
    private final Clock clock;

    public RealtimePublisher(URI broadcastUrl, String secretKey, ActiveUserDirectory directory, TaskApiClient taskApi,
            HttpClient http, Clock clock) {
        Objects.requireNonNull(broadcastUrl, "broadcastUrl");
        String scheme = broadcastUrl.getScheme();
        if (!("http".equals(scheme) || "https".equals(scheme))
                || !GATEWAY_BROADCAST_PATH.equals(broadcastUrl.getPath())
                || broadcastUrl.getRawQuery() != null || broadcastUrl.getRawUserInfo() != null) {
            throw new IllegalArgumentException("realtime.broadcast-url must be the gateway's " + GATEWAY_BROADCAST_PATH
                    + " route without query or user info");
        }
        this.broadcastUrl = broadcastUrl;
        this.secretKey = secretKey == null ? "" : secretKey.strip();
        this.directory = Objects.requireNonNull(directory, "directory");
        this.taskApi = Objects.requireNonNull(taskApi, "taskApi");
        this.http = Objects.requireNonNull(http, "http");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** A JDK client with the five-second connect deadline; the request carries the read deadline. */
    public static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /**
     * One publish attempt.
     *
     * @param signalId the DeliveryWork ID, stable across retries
     * @param attemptCount the attempt this is (1-based), for backoff
     */
    public DeliveryOutcome publish(long signalId, UUID recipientId, long taskId, Instant occurredAt, int attemptCount) {
        if (signalId <= 0 || recipientId == null || taskId <= 0 || occurredAt == null) {
            return new DeliveryOutcome.Failed("invalid_work");
        }
        switch (directory.status(recipientId)) {
            case INACTIVE -> {
                return new DeliveryOutcome.Suppressed("recipient_inactive");
            }
            case UNAVAILABLE -> {
                return retry(attemptCount, "dependency_unavailable");
            }
            case ACTIVE -> {
                // continue
            }
        }
        try {
            AccessCheck check = new AccessCheck(taskId, recipientId);
            if (!taskApi.checkAccess(List.of(check)).contains(check)) {
                return new DeliveryOutcome.Suppressed("access_revoked");
            }
        } catch (TaskApiUnavailableException e) {
            return retry(attemptCount, "dependency_unavailable");
        }
        if (secretKey.isEmpty()) {
            return retry(attemptCount, "publisher_not_configured");
        }
        HttpRequest request = HttpRequest.newBuilder(broadcastUrl)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("apikey", secretKey)
                .POST(HttpRequest.BodyPublishers.ofString(body(signalId, recipientId, occurredAt)))
                .build();
        int status;
        try {
            status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException e) {
            // Includes timeouts after the request may have been accepted: resending is harmless.
            log.warn("realtime publish failed for signal {}: {}", signalId, e.getClass().getSimpleName());
            return retry(attemptCount, "realtime_unreachable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return retry(attemptCount, "realtime_unreachable");
        }
        if (status / 100 == 2) {
            return new DeliveryOutcome.Sent("broadcast_accepted");
        }
        log.warn("realtime publish for signal {} answered {}", signalId, status);
        if (status == 401 || status == 403) {
            // Misconfigured or rotated key: visible, retried, failed after the attempt limit.
            return retry(attemptCount, "realtime_unauthorized");
        }
        if (status == 408 || status == 429 || status / 100 == 5) {
            return retry(attemptCount, "realtime_unavailable");
        }
        return new DeliveryOutcome.Failed("realtime_rejected");
    }

    /** {@code {messages:[{topic,event,private:true,payload:{signalId,occurredAt}}]}}; inputs are typed, no escaping needed. */
    static String body(long signalId, UUID recipientId, Instant occurredAt) {
        return "{\"messages\":[{\"topic\":\"user:" + recipientId + "\",\"event\":\"" + EVENT
                + "\",\"private\":true,\"payload\":{\"signalId\":\"" + signalId + "\",\"occurredAt\":\""
                + occurredAt + "\"}}]}";
    }

    private DeliveryOutcome retry(int attemptCount, String code) {
        return new DeliveryOutcome.Retry(clock.instant().plus(Backoff.after(Math.max(attemptCount, 1))), code);
    }

    @Override
    public String toString() {
        return "RealtimePublisher[url=" + broadcastUrl + ", secretKey=" + (secretKey.isEmpty() ? "<unset>" : "<redacted>") + "]";
    }
}
