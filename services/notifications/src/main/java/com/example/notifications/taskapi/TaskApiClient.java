package com.example.notifications.taskapi;

import com.example.notifications.service.RecipientOutcome;
import com.example.notifications.service.TaskEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/**
 * The notification side of the internal task API (contracts/http-api.md "Internal task API",
 * contracts/delivery.md). Built on the {@code taskApiClient} {@link RestClient} of
 * {@link com.example.notifications.security.TaskApiClientConfiguration}: service credential,
 * five-second connect and read deadlines.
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

    private static final Pattern FAILURE_CODE = Pattern.compile("[a-z][a-z_]{0,63}");

    private final RestClient client;

    public TaskApiClient(RestClient client) {
        this.client = client;
    }

    // ------------------------------------------------------------------ wire records

    record ClaimRequest(String workerId, int batchSize) {
    }

    record ReminderDto(String type, Instant dueAt) {
    }

    record EventDto(String eventId, int schemaVersion, String eventType, String taskId, UUID actorId,
            Instant occurredAt, List<UUID> recipientIds, ReminderDto reminder, String claimToken, Instant leaseUntil) {
    }

    record ClaimResponse(List<EventDto> events) {
    }

    record OutcomeDto(UUID recipientId, String outcome) {
    }

    record AckRequest(String claimToken, List<OutcomeDto> outcomes) {
    }

    record RetryRequest(String claimToken, String failureCode) {
    }

    record ResolveRequest(String claimToken) {
    }

    record ResolveResponse(String eventId, List<UUID> recipients, List<UUID> suppressed) {
    }

    record CheckDto(String taskId, UUID userId) {
    }

    record CheckRequest(List<CheckDto> checks) {
    }

    record ResultDto(String taskId, UUID userId, boolean allowed) {
    }

    record CheckResponse(List<ResultDto> results) {
    }

    // ------------------------------------------------------------------ outbox

    public List<ClaimedEvent> claim(String workerId, int batchSize) {
        if (batchSize < 1 || batchSize > MAX_BATCH) {
            throw new IllegalArgumentException("batchSize must be 1.." + MAX_BATCH);
        }
        if (workerId == null || workerId.isBlank() || workerId.length() > 200) {
            throw new IllegalArgumentException("workerId must be 1..200 characters");
        }
        ClaimResponse response = post("outbox claim", "/outbox/claim", 0, new ClaimRequest(workerId, batchSize),
                ClaimResponse.class);
        if (response == null || response.events() == null) {
            throw new TaskApiUnavailableException("outbox claim: malformed response", null);
        }
        List<ClaimedEvent> claimed = new ArrayList<>(response.events().size());
        for (EventDto dto : response.events()) {
            try {
                TaskEvent event = new TaskEvent(id(dto.eventId()), dto.schemaVersion(), dto.eventType(), id(dto.taskId()),
                        dto.actorId(), dto.occurredAt(), dto.recipientIds(),
                        dto.reminder() == null ? null : new TaskEvent.Reminder(dto.reminder().type(), dto.reminder().dueAt()));
                claimed.add(new ClaimedEvent(event, dto.claimToken(), dto.leaseUntil()));
            } catch (RuntimeException malformed) {
                throw new TaskApiUnavailableException("outbox claim: malformed event", null);
            }
        }
        return claimed;
    }

    public void acknowledge(long eventId, String claimToken, Map<UUID, RecipientOutcome> outcomes) {
        List<OutcomeDto> dtos = outcomes.entrySet().stream()
                .map(e -> new OutcomeDto(e.getKey(), e.getValue().name().toLowerCase(Locale.ROOT)))
                .toList();
        post("outbox ack", "/outbox/{eventId}/ack", eventId, new AckRequest(claimToken, dtos), Void.class, eventId);
    }

    public void retry(long eventId, String claimToken, String failureCode) {
        if (failureCode == null || !FAILURE_CODE.matcher(failureCode).matches()) {
            throw new IllegalArgumentException("failure codes are sanitized identifiers");
        }
        post("outbox retry", "/outbox/{eventId}/retry", eventId, new RetryRequest(claimToken, failureCode), Void.class,
                eventId);
    }

    public ResolvedEvent resolve(long eventId, String claimToken) {
        ResolveResponse response = post("outbox resolve", "/outbox/{eventId}/resolve", eventId,
                new ResolveRequest(claimToken), ResolveResponse.class, eventId);
        if (response == null || response.recipients() == null || response.suppressed() == null) {
            throw new TaskApiUnavailableException("outbox resolve: malformed response", null);
        }
        return new ResolvedEvent(eventId, response.recipients(), response.suppressed());
    }

    // ------------------------------------------------------------------ authorization

    /** The subset of {@code checks} the task API currently allows. */
    public Set<AccessCheck> checkAccess(Collection<AccessCheck> checks) {
        List<AccessCheck> distinct = List.copyOf(new LinkedHashSet<>(checks));
        Set<AccessCheck> allowed = new HashSet<>();
        for (int from = 0; from < distinct.size(); from += MAX_BATCH) {
            List<AccessCheck> batch = distinct.subList(from, Math.min(from + MAX_BATCH, distinct.size()));
            CheckRequest request = new CheckRequest(batch.stream()
                    .map(c -> new CheckDto(Long.toString(c.taskId()), c.userId())).toList());
            CheckResponse response = post("authorization check", "/authorization/check", 0, request, CheckResponse.class);
            if (response == null || response.results() == null) {
                throw new TaskApiUnavailableException("authorization check: malformed response", null);
            }
            Set<AccessCheck> asked = Set.copyOf(batch);
            for (ResultDto result : response.results()) {
                if (!result.allowed() || result.userId() == null) {
                    continue;
                }
                AccessCheck answer;
                try {
                    answer = new AccessCheck(id(result.taskId()), result.userId());
                } catch (RuntimeException malformed) {
                    throw new TaskApiUnavailableException("authorization check: malformed response", null);
                }
                // Only answers to questions asked: a confused response can never widen access.
                if (asked.contains(answer)) {
                    allowed.add(answer);
                }
            }
        }
        return allowed;
    }

    // ------------------------------------------------------------------ transport

    private <T> T post(String operation, String path, long eventId, Object body, Class<T> type, Object... uriVariables) {
        try {
            return client.post().uri(path, uriVariables)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(body)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status == 409) {
                            throw new StaleClaimException(eventId);
                        }
                        if (status < 200 || status >= 300) {
                            // Never the body: it may carry internal hosts or stack details.
                            throw new TaskApiUnavailableException(operation + " answered " + status, null);
                        }
                        return type == Void.class || status == 204 ? null : response.bodyTo(type);
                    });
        } catch (ResourceAccessException e) {
            throw new TaskApiUnavailableException(operation, e);
        } catch (TaskApiUnavailableException | StaleClaimException e) {
            throw e;
        } catch (RuntimeException e) {
            // Unreadable bodies and other client-side failures: the dependency gave no usable answer.
            throw new TaskApiUnavailableException(operation, null);
        }
    }

    private static long id(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("not a canonical ID");
        }
        return Long.parseLong(value);
    }
}
