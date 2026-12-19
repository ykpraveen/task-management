package com.example.notifications.delivery;

import com.example.notifications.taskapi.TaskApiClient;
import java.net.URI;
import java.time.Clock;

/**
 * Email delivery (T095; contracts/delivery.md "Email"). Becomes a Spring bean in T095.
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
        throw new UnsupportedOperationException("T095: email delivery");
    }
}
