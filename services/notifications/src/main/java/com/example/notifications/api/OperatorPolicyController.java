package com.example.notifications.api;

import com.example.notifications.operations.ApiException;
import com.example.notifications.persistence.DeliveryPolicyRepository;
import com.example.notifications.persistence.DeliveryPolicyRepository.PolicyState;
import java.time.Clock;
import java.time.Instant;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Global email policy for operators (T100; contracts/delivery.md "Email", contracts/http-api.md
 * "Operational surfaces"). Internal only: {@code InternalServiceSecurity} admits the operator
 * credential alone, so ordinary users can never toggle email.
 *
 * <p>{@code mode} is {@code capture} (send through the local synthetic-only capture SMTP, the
 * only adapter there is) or {@code disabled}. There is no real-email mode. The change is
 * idempotent: repeating it reports {@code changed:false} and touches nothing.
 */
@RestController
@Profile("!migrate")
@RequestMapping("/internal/v1/operator/delivery-policy/email")
public class OperatorPolicyController {

    private static final Logger log = LoggerFactory.getLogger(OperatorPolicyController.class);
    private static final Pattern ACTOR = Pattern.compile("[A-Za-z0-9._@+-]{1,200}");

    private final DeliveryPolicyRepository policies;
    private final Clock clock;

    public OperatorPolicyController(DeliveryPolicyRepository policies, Clock clock) {
        this.policies = policies;
        this.clock = clock;
    }

    /** {@code actor}: the operator's name or email, recorded with the change. */
    public record PolicyRequest(String mode, String actor) {
    }

    public record PolicyResponse(String channel, String mode, String epoch, Instant updatedAt, String updatedBy,
            boolean changed, int suppressedPending) {
        static PolicyResponse of(PolicyState state) {
            return new PolicyResponse(state.channel(), state.enabled() ? "capture" : "disabled",
                    Long.toString(state.epoch()), state.updatedAt(), state.updatedBy(), state.changed(),
                    state.suppressedPending());
        }
    }

    @GetMapping
    public PolicyResponse current() {
        return PolicyResponse.of(policies.current(DeliveryPolicyRepository.EMAIL).orElseThrow(ApiException::notFound));
    }

    @PutMapping
    public PolicyResponse change(@RequestBody PolicyRequest request) {
        if (request == null || request.mode() == null
                || !(request.mode().equals("capture") || request.mode().equals("disabled"))) {
            throw ApiException.validation("mode", "INVALID_VALUE", "Choose capture or disabled.");
        }
        if (request.actor() == null || !ACTOR.matcher(request.actor()).matches()) {
            throw ApiException.validation("actor", "REQUIRED", "Name the operator making the change.");
        }
        boolean enable = request.mode().equals("capture");
        PolicyState state = policies.change(DeliveryPolicyRepository.EMAIL, enable, request.actor(), clock.instant())
                .orElseThrow(ApiException::notFound);
        if (state.changed()) {
            log.info("email policy set to {} at epoch {} by {}; {} pending email(s) suppressed",
                    request.mode(), state.epoch(), request.actor(), state.suppressedPending());
        }
        return PolicyResponse.of(state);
    }
}
