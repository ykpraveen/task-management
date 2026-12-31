package com.example.notifications.delivery;

import com.example.notifications.taskapi.AccessCheck;
import com.example.notifications.taskapi.TaskApiClient;
import com.example.notifications.taskapi.TaskApiUnavailableException;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;

/**
 * Email delivery (T095; contracts/delivery.md "Email").
 *
 * <p>Rules the implementation must meet (tested by EmailDeliveryServiceTest), checked in this order
 * immediately before submitting:
 * <ol>
 *   <li>A job whose stored state is {@code unknown} is never submitted again: {@code Unknown}.</li>
 *   <li>Policy: disabled now is {@code Suppressed("policy_disabled")}; a job from another epoch is
 *       {@code Suppressed("policy_epoch_changed")}, even if email is enabled again.</li>
 *   <li>Eligibility: notification types without an {@link EmailTemplate} are {@code Suppressed("not_eligible")}.</li>
 *   <li>Recipient active with an address, else {@code Suppressed("recipient_inactive")}; current task
 *       access through the task API, else {@code Suppressed("access_revoked")}. Either dependency
 *       unavailable is a {@code Retry} with {@code dependency_unavailable} and nothing is sent.</li>
 * </ol>
 * The message carries the stable key {@code "email-" + workId}, the generic template and
 * {@code siteUrl + "/tasks/" + taskId}. Adapter results map: Accepted -> {@code Sent};
 * RetryableBeforeAcceptance -> {@code Retry} after {@code min(2^(attempt-1) s, 60 s)}, or
 * {@code Failed} once {@value #MAX_ATTEMPTS} attempts are used; Rejected -> {@code Failed};
 * Unknown, or any exception thrown by the adapter -> {@code Unknown}.
 */
public class EmailDeliveryService {

    public static final int MAX_ATTEMPTS = 10;

    private final EmailAdapter adapter;
    private final EmailPolicyStore policy;
    private final RecipientDirectory directory;
    private final TaskApiClient taskApi;
    private final URI siteUrl;
    private final Clock clock;

    public EmailDeliveryService(EmailAdapter adapter, EmailPolicyStore policy, RecipientDirectory directory,
            TaskApiClient taskApi, URI siteUrl, Clock clock) {
        this.adapter = adapter;
        this.policy = policy;
        this.directory = directory;
        this.taskApi = taskApi;
        this.siteUrl = siteUrl;
        this.clock = clock;
    }

    public EmailDeliveryResult deliver(EmailJob job) {
        // 1. An ambiguous earlier submission is never resubmitted automatically.
        if ("unknown".equals(job.state())) {
            return new EmailDeliveryResult.Unknown("earlier_submission_unknown");
        }

        // 2. Policy, read now, immediately before any other work.
        EmailPolicy current = policy.current();
        if (!current.enabled()) {
            return new EmailDeliveryResult.Suppressed("policy_disabled");
        }
        if (current.epoch() != job.policyEpoch()) {
            return new EmailDeliveryResult.Suppressed("policy_epoch_changed");
        }

        // 3. Eligibility: only the generic templates email.
        Optional<EmailTemplate> template = Arrays.stream(EmailTemplate.values())
                .filter(t -> t.notificationType().equals(job.notificationType()))
                .findFirst();
        if (template.isEmpty()) {
            return new EmailDeliveryResult.Suppressed("not_eligible");
        }

        // 4. Recipient activity and current task access; an unavailable dependency sends nothing.
        Optional<String> address;
        try {
            address = directory.activeAddress(job.recipientId());
        } catch (DataAccessException e) {
            return retryLater(job, "dependency_unavailable");
        }
        if (address.isEmpty()) {
            return new EmailDeliveryResult.Suppressed("recipient_inactive");
        }
        AccessCheck check = new AccessCheck(job.taskId(), job.recipientId());
        try {
            if (!taskApi.checkAccess(List.of(check)).contains(check)) {
                return new EmailDeliveryResult.Suppressed("access_revoked");
            }
        } catch (TaskApiUnavailableException e) {
            return retryLater(job, "dependency_unavailable");
        }

        EmailMessage message = new EmailMessage("email-" + job.workId(), address.get(), template.get(),
                taskLink(job.taskId()));
        SubmitOutcome outcome;
        try {
            outcome = adapter.submit(message);
        } catch (RuntimeException e) {
            // The adapter may have handed the message over before failing: ambiguous.
            return new EmailDeliveryResult.Unknown("adapter_exception");
        }
        return switch (outcome) {
            case SubmitOutcome.Accepted accepted -> new EmailDeliveryResult.Sent(accepted.providerReceipt());
            case SubmitOutcome.RetryableBeforeAcceptance retryable -> retryLater(job, retryable.code());
            case SubmitOutcome.Rejected rejected -> new EmailDeliveryResult.Failed(rejected.code());
            case SubmitOutcome.Unknown unknown -> new EmailDeliveryResult.Unknown(unknown.code());
        };
    }

    /** {@code siteUrl + "/tasks/" + taskId}, keeping any base path of the site URL. */
    private URI taskLink(long taskId) {
        String base = siteUrl.toString();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + "/tasks/" + taskId);
    }

    private EmailDeliveryResult retryLater(EmailJob job, String code) {
        if (job.attemptCount() >= MAX_ATTEMPTS) {
            return new EmailDeliveryResult.Failed(code);
        }
        Instant at = clock.instant().plus(Backoff.after(job.attemptCount()));
        return new EmailDeliveryResult.Retry(at, code);
    }
}
