package com.example.notifications.api;

import com.example.notifications.operations.ApiException;
import com.example.notifications.operations.ProblemCode;
import com.example.notifications.persistence.DeliveryWorkRepository;
import com.example.notifications.persistence.DeliveryWorkRepository.ReplayRefusal;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Explicit safe replay of retained delivery failures (T093; contracts/delivery.md, contracts/http-api.md
 * "Operational surfaces"). Internal only: {@code InternalServiceSecurity} admits the operator credential
 * alone. Failed work and unknown Realtime hints are requeued with a fresh attempt budget and an audit
 * row naming the operator and time; unknown email is refused, since SMTP cannot deduplicate an
 * ambiguous earlier submission.
 */
@RestController
@Profile("!migrate")
@RequestMapping("/internal/v1/operator/delivery-work")
public class OperatorDeliveryController {

    private static final Pattern ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Pattern ACTOR = Pattern.compile("[A-Za-z0-9._@+-]{1,200}");

    private final DeliveryWorkRepository work;
    private final Clock clock;

    public OperatorDeliveryController(DeliveryWorkRepository work, Clock clock) {
        this.work = work;
        this.clock = clock;
    }

    /** {@code actor}: the operator's name or email, recorded with the replay. */
    public record ReplayRequest(String actor) {
    }

    public record ReplayResponse(String workId, String state) {
    }

    @PostMapping("/{workId}/replay")
    public ReplayResponse replay(@PathVariable String workId, @RequestBody ReplayRequest request) {
        if (workId == null || !ID.matcher(workId).matches()) {
            throw ApiException.validation("workId", "INVALID_ID", "The delivery work ID is invalid.");
        }
        if (request == null || request.actor() == null || !ACTOR.matcher(request.actor()).matches()) {
            throw ApiException.validation("actor", "REQUIRED", "Name the operator performing the replay.");
        }
        long id;
        try {
            id = Long.parseLong(workId);
        } catch (NumberFormatException e) {
            throw ApiException.validation("workId", "INVALID_ID", "The delivery work ID is invalid.");
        }
        Optional<ReplayRefusal> refusal = work.replay(id, request.actor(), clock.instant());
        if (refusal.isEmpty()) {
            return new ReplayResponse(workId, "pending");
        }
        throw switch (refusal.get()) {
            case NOT_FOUND -> ApiException.notFound();
            case AMBIGUOUS_EMAIL -> new ApiException(ProblemCode.REPLAY_REFUSED,
                    "The earlier email submission is unknown and may have been accepted; investigate instead of replaying.",
                    List.of(), Map.of("reason", "ambiguous_email"));
            case NOT_REPLAYABLE -> new ApiException(ProblemCode.REPLAY_REFUSED,
                    "Only failed delivery work, or unknown Realtime hints, can be replayed.",
                    List.of(), Map.of("reason", "not_replayable"));
        };
    }
}
