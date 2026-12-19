package com.example.tasks.api;

import com.example.tasks.delivery.RecipientOutcome;
import com.example.tasks.delivery.Reminder;
import com.example.tasks.delivery.ReminderScheduler;
import com.example.tasks.delivery.TaskOutboxService;
import com.example.tasks.delivery.TaskOutboxService.AccessCheck;
import com.example.tasks.delivery.TaskOutboxService.ClaimedEvent;
import com.example.tasks.delivery.TaskOutboxService.ResolvedEvent;
import com.example.tasks.operations.ApiException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The internal delivery contract for the notification worker (contracts/http-api.md "Internal task
 * API"; wire format shared with the notification service's {@code TaskApiClient}). Never publicly
 * routed; {@code InternalServiceSecurity} requires the notification service's credential with the
 * {@code outbox}, {@code reminders} or {@code authorization} scope. IDs are canonical decimal
 * strings, user IDs UUIDs, times RFC 3339. Payloads carry no task text.
 */
@RestController
@Profile("!migrate")
@RequestMapping("/internal/v1")
public class InternalDeliveryController {

    private final TaskOutboxService outbox;
    private final ReminderScheduler reminders;

    public InternalDeliveryController(TaskOutboxService outbox, ReminderScheduler reminders) {
        this.outbox = outbox;
        this.reminders = reminders;
    }

    // ------------------------------------------------------------------ outbox

    public record ClaimRequest(String workerId, Integer batchSize) {
    }

    public record ReminderDto(String type, Instant dueAt) {
    }

    public record EventDto(String eventId, int schemaVersion, String eventType, String taskId, UUID actorId,
            Instant occurredAt, List<UUID> recipientIds, ReminderDto reminder, String claimToken, Instant leaseUntil) {
    }

    public record ClaimResponse(List<EventDto> events) {
    }

    @PostMapping("/outbox/claim")
    public ClaimResponse claim(@RequestBody ClaimRequest request) {
        if (request == null || request.batchSize() == null) {
            throw ApiException.validation("batchSize", "REQUIRED", "batchSize is required.");
        }
        List<EventDto> events = outbox.claim(request.workerId(), request.batchSize()).stream()
                .map(InternalDeliveryController::dto).toList();
        return new ClaimResponse(events);
    }

    public record OutcomeDto(UUID recipientId, String outcome) {
    }

    public record AckRequest(String claimToken, List<OutcomeDto> outcomes) {
    }

    @PostMapping("/outbox/{eventId}/ack")
    public ResponseEntity<Void> acknowledge(@PathVariable String eventId, @RequestBody AckRequest request) {
        long id = RequestValues.id(eventId, "eventId");
        if (request == null || request.outcomes() == null) {
            throw ApiException.validation("outcomes", "REQUIRED", "Report one outcome for each original recipient.");
        }
        Map<UUID, RecipientOutcome> outcomes = new LinkedHashMap<>();
        for (OutcomeDto outcome : request.outcomes()) {
            if (outcome == null || outcome.recipientId() == null || outcomes.containsKey(outcome.recipientId())) {
                throw ApiException.validation("outcomes", "INVALID", "Report one outcome for each original recipient.");
            }
            outcomes.put(outcome.recipientId(), outcome(outcome.outcome()));
        }
        outbox.acknowledge(id, request.claimToken(), outcomes);
        return ResponseEntity.noContent().build();
    }

    public record RetryRequest(String claimToken, String failureCode) {
    }

    @PostMapping("/outbox/{eventId}/retry")
    public ResponseEntity<Void> retry(@PathVariable String eventId, @RequestBody RetryRequest request) {
        long id = RequestValues.id(eventId, "eventId");
        outbox.retry(id, request == null ? null : request.claimToken(), request == null ? null : request.failureCode());
        return ResponseEntity.noContent().build();
    }

    public record ResolveRequest(String claimToken) {
    }

    public record ResolveResponse(String eventId, List<UUID> recipients, List<UUID> suppressed) {
    }

    @PostMapping("/outbox/{eventId}/resolve")
    public ResolveResponse resolve(@PathVariable String eventId, @RequestBody ResolveRequest request) {
        long id = RequestValues.id(eventId, "eventId");
        ResolvedEvent resolved = outbox.resolve(id, request == null ? null : request.claimToken());
        return new ResolveResponse(Long.toString(resolved.eventId()), resolved.recipients(), resolved.suppressed());
    }

    // ------------------------------------------------------------------ reminders

    public record EvaluateResponse(int created) {
    }

    /** Idempotent bounded scan from the server clock; the caller supplies no task state. */
    @PostMapping("/reminders/evaluate")
    public EvaluateResponse evaluate() {
        return new EvaluateResponse(reminders.evaluate().size());
    }

    // ------------------------------------------------------------------ authorization

    public record CheckDto(String taskId, UUID userId) {
    }

    public record CheckRequest(List<CheckDto> checks) {
    }

    public record ResultDto(String taskId, UUID userId, boolean allowed) {
    }

    public record CheckResponse(List<ResultDto> results) {
    }

    @PostMapping("/authorization/check")
    public CheckResponse check(@RequestBody CheckRequest request) {
        if (request == null || request.checks() == null) {
            throw ApiException.validation("checks", "REQUIRED", "Check between 1 and 100 pairs.");
        }
        List<AccessCheck> checks = new ArrayList<>(request.checks().size());
        for (CheckDto dto : request.checks()) {
            if (dto == null || dto.userId() == null) {
                throw ApiException.validation("checks", "INVALID", "Each check needs a task ID and a user ID.");
            }
            checks.add(new AccessCheck(RequestValues.id(dto.taskId(), "taskId"), dto.userId()));
        }
        List<Boolean> allowed = outbox.checkAccess(checks);
        List<ResultDto> results = new ArrayList<>(checks.size());
        for (int i = 0; i < checks.size(); i++) {
            results.add(new ResultDto(Long.toString(checks.get(i).taskId()), checks.get(i).userId(), allowed.get(i)));
        }
        return new CheckResponse(results);
    }

    // ------------------------------------------------------------------ mapping

    private static EventDto dto(ClaimedEvent event) {
        Reminder reminder = event.reminder();
        return new EventDto(Long.toString(event.eventId()), event.schemaVersion(), event.eventType(),
                Long.toString(event.taskId()), event.actorId(), event.occurredAt(), event.recipientIds(),
                reminder == null ? null : new ReminderDto(reminder.type().wireValue(), reminder.dueAt()),
                event.claimToken(), event.leaseUntil());
    }

    private static RecipientOutcome outcome(String wire) {
        if (wire != null) {
            switch (wire) {
                case "delivered" -> {
                    return RecipientOutcome.DELIVERED;
                }
                case "suppressed" -> {
                    return RecipientOutcome.SUPPRESSED;
                }
                default -> {
                    // fall through to the validation error
                }
            }
        }
        throw ApiException.validation("outcomes", "INVALID", "Outcomes are delivered or suppressed.");
    }
}
