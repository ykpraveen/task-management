package com.example.notifications.taskapi;

import com.example.notifications.service.RecipientOutcome;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.client.RestClient;

/**
 * The notification side of the internal task API (contracts/http-api.md "Internal task API",
 * contracts/delivery.md). Built on the {@code taskApiClient} {@link RestClient} of
 * {@link com.example.notifications.security.TaskApiClientConfiguration}: service credential,
 * five-second connect and read deadlines. Becomes a Spring bean with the worker (T093/T094).
 *
 * <p>Wire contract, shared with the task API's InternalDeliveryController (T090); all IDs are
 * canonical decimal strings, user IDs UUIDs, times RFC 3339:
 * <ul>
 *   <li>{@code POST /outbox/claim} {@code {"workerId","batchSize"}} -> {@code {"events":[{"eventId",
 *       "schemaVersion","eventType","taskId","actorId"|null,"occurredAt","recipientIds":[..],
 *       "reminder":{"type","dueAt"}|null,"claimToken","leaseUntil"}]}}</li>
 *   <li>{@code POST /outbox/{eventId}/ack} {@code {"claimToken","outcomes":[{"recipientId",
 *       "outcome":"delivered|suppressed"}]}} -> 204; 409 for a stale claim</li>
 *   <li>{@code POST /outbox/{eventId}/retry} {@code {"claimToken","failureCode"}} -> 204; 409 stale</li>
 *   <li>{@code POST /outbox/{eventId}/resolve} {@code {"claimToken"}} -> {@code {"eventId",
 *       "recipients":[..],"suppressed":[..]}}; 409 stale</li>
 *   <li>{@code POST /authorization/check} {@code {"checks":[{"taskId","userId"}]}} (1..100) ->
 *       {@code {"results":[{"taskId","userId","allowed":true|false}]}}</li>
 * </ul>
 *
 * <p>Rules (tested by NotificationIntegrationTest): batch sizes 1..{@value #MAX_BATCH} and failure
 * codes matching {@code [a-z][a-z_]{0,63}} are checked before any call (IllegalArgumentException);
 * {@link #checkAccess} splits larger inputs into batches of at most {@value #MAX_BATCH}; connect
 * failures, timeouts, 429 and 5xx raise {@link TaskApiUnavailableException}; 409 raises
 * {@link StaleClaimException}; nothing is retried automatically, so an unsafe POST is sent once.
 */
public class TaskApiClient {

    public static final int MAX_BATCH = 100;

    private final RestClient client;

    public TaskApiClient(RestClient client) {
        this.client = client;
    }

    public List<ClaimedEvent> claim(String workerId, int batchSize) {
        throw new UnsupportedOperationException("T093: outbox claim client");
    }

    public void acknowledge(long eventId, String claimToken, Map<UUID, RecipientOutcome> outcomes) {
        throw new UnsupportedOperationException("T093: outbox ack client");
    }

    public void retry(long eventId, String claimToken, String failureCode) {
        throw new UnsupportedOperationException("T093: outbox retry client");
    }

    public ResolvedEvent resolve(long eventId, String claimToken) {
        throw new UnsupportedOperationException("T093: outbox resolve client");
    }

    /** The subset of {@code checks} the task API currently allows. */
    public Set<AccessCheck> checkAccess(Collection<AccessCheck> checks) {
        throw new UnsupportedOperationException("T094: authorization check client");
    }
}
