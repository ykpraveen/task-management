package com.example.notifications.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.notifications.delivery.EmailDeliveryResult.Failed;
import com.example.notifications.delivery.EmailDeliveryResult.Retry;
import com.example.notifications.delivery.EmailDeliveryResult.Sent;
import com.example.notifications.delivery.EmailDeliveryResult.Suppressed;
import com.example.notifications.delivery.EmailDeliveryResult.Unknown;
import com.example.notifications.delivery.EmailPolicyHistory.Interval;
import com.example.notifications.taskapi.AccessCheck;
import com.example.notifications.taskapi.TaskApiClient;
import com.example.notifications.taskapi.TaskApiUnavailableException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mail.javamail.JavaMailSender;

/**
 * Email delivery decisions (T082; contracts/delivery.md "Email", data-model.md DeliveryWork and
 * DeliveryPolicy): policy epochs, suppression of disabled-period work, stable idempotency keys,
 * ambiguous SMTP outcomes and no automatic replay of unknown submissions. The adapter is a fake
 * receiver that records every submission; nothing here claims exactly-once external sending.
 */
class EmailDeliveryServiceTest {

    static final Instant NOW = Instant.parse("2026-11-20T09:00:00Z");
    static final URI SITE = URI.create("http://localhost:8080");
    static final long TASK_ID = 9_007_199_254_740_993L;
    static final long WORK_ID = 9_007_199_254_740_995L;
    static final UUID RECIPIENT = UUID.fromString("6f1c2b8e-4d3a-4f5e-9a7b-1c2d3e4f5a6b");
    static final String ADDRESS = "assignee@demo.invalid";
    static final long EPOCH = 4;

    FakeAdapter adapter;
    MutablePolicy policy;
    RecipientDirectory directory;
    TaskApiClient taskApi;
    EmailDeliveryService service;

    @BeforeEach
    void setUp() {
        adapter = new FakeAdapter();
        policy = new MutablePolicy(new EmailPolicy(true, EPOCH));
        directory = mock(RecipientDirectory.class);
        taskApi = mock(TaskApiClient.class);
        when(directory.activeAddress(RECIPIENT)).thenReturn(Optional.of(ADDRESS));
        when(taskApi.checkAccess(anyCollection())).thenReturn(Set.of(new AccessCheck(TASK_ID, RECIPIENT)));
        service = newService();
    }

    EmailDeliveryService newService() {
        return new EmailDeliveryService(adapter, policy, directory, taskApi, SITE, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    static EmailJob job(String notificationType) {
        return job(notificationType, EPOCH, "pending", 1);
    }

    static EmailJob job(String notificationType, long epoch, String state, int attempt) {
        return new EmailJob(WORK_ID, 77L, RECIPIENT, TASK_ID, notificationType, NOW.minusSeconds(30), epoch, state, attempt);
    }

    // ------------------------------------------------------------------ policy epochs

    @Nested
    class PolicyEpochs {

        @Test
        void sendsNothingWhileEmailIsDisabled() {
            policy.current = new EmailPolicy(false, EPOCH + 1);

            assertThat(service.deliver(job("assigned"))).isEqualTo(new Suppressed("policy_disabled"));
            assertThat(adapter.submissions).isEmpty();
        }

        @Test
        void workFromAnEarlierEpochStaysSuppressedAfterReenabling() {
            // Disabled (epoch 5) then enabled again (epoch 6): backlog from epoch 4 is not revived.
            policy.current = new EmailPolicy(true, EPOCH + 2);

            assertThat(service.deliver(job("assigned"))).isEqualTo(new Suppressed("policy_epoch_changed"));
            assertThat(adapter.submissions).isEmpty();
        }

        @Test
        void workFromTheCurrentEnabledEpochIsSent() {
            assertThat(service.deliver(job("assigned"))).isInstanceOf(Sent.class);
            assertThat(adapter.submissions).hasSize(1);
        }

        @Test
        void checksThePolicyImmediatelyBeforeEachSubmission() {
            assertThat(service.deliver(job("due_soon"))).isInstanceOf(Sent.class);
            policy.current = new EmailPolicy(false, EPOCH + 1);

            assertThat(service.deliver(job("overdue"))).isEqualTo(new Suppressed("policy_disabled"));
            assertThat(adapter.submissions).hasSize(1);
        }
    }

    // ------------------------------------------------------------------ disabled-period suppression

    @Nested
    class DisabledPeriods {

        // Epoch 1 disabled (the default) until 08:00, epoch 2 enabled until 08:30,
        // epoch 3 disabled until 08:45, epoch 4 enabled since.
        final EmailPolicyHistory history = new EmailPolicyHistory(List.of(
                new Interval(1, false, Instant.parse("2026-11-01T00:00:00Z"), Instant.parse("2026-11-20T08:00:00Z")),
                new Interval(2, true, Instant.parse("2026-11-20T08:00:00Z"), Instant.parse("2026-11-20T08:30:00Z")),
                new Interval(3, false, Instant.parse("2026-11-20T08:30:00Z"), Instant.parse("2026-11-20T08:45:00Z")),
                new Interval(4, true, Instant.parse("2026-11-20T08:45:00Z"), null)));

        @ParameterizedTest(name = "event at {0} -> enabled epoch {1}")
        @CsvSource({
                "2026-11-19T12:00:00Z, -1",
                "2026-11-20T07:59:59.999Z, -1",
                "2026-11-20T08:00:00Z, 2",
                "2026-11-20T08:29:59Z, 2",
                "2026-11-20T08:30:00Z, -1",
                "2026-11-20T08:44:59Z, -1",
                "2026-11-20T08:45:00Z, 4",
                "2026-11-20T09:30:00Z, 4"})
        void decidesByTheSourceEventTimeNotTheProcessingTime(Instant occurredAt, long expectedEpoch) {
            OptionalLong epoch = history.enabledEpochAt(occurredAt);
            if (expectedEpoch < 0) {
                assertThat(epoch).as("events while disabled produce no sendable backlog").isEmpty();
            } else {
                assertThat(epoch).hasValue(expectedEpoch);
            }
        }

        @Test
        void anEventDelayedFromAnEnabledPeriodIntoTheNextIsNotSent() {
            // Created in epoch 2, processed only now in epoch 4 after a disabled interval.
            assertThat(service.deliver(job("assigned", 2, "pending", 1))).isEqualTo(new Suppressed("policy_epoch_changed"));
            assertThat(adapter.submissions).isEmpty();
        }

        @Test
        void anEmptyHistoryMeansEmailWasNeverEnabled() {
            assertThat(new EmailPolicyHistory(List.of()).enabledEpochAt(NOW)).isEmpty();
        }
    }

    // ------------------------------------------------------------------ eligibility and current access

    @Nested
    class Rechecks {

        @ParameterizedTest
        @ValueSource(strings = {"assigned", "reassigned", "deadline_request_submitted", "deadline_request_approved",
                "deadline_request_declined", "due_soon", "overdue"})
        void emailsOnlyEligibleNotificationTypes(String type) {
            assertThat(service.deliver(job(type))).isInstanceOf(Sent.class);
        }

        @ParameterizedTest
        @ValueSource(strings = {"comment_added", "file_added", "deadline_changed", "status_changed", "blocked",
                "cancelled", "reopened", "deadline_request_withdrawn", "deadline_request_superseded"})
        void keepsAllOtherUpdatesInApp(String type) {
            assertThat(service.deliver(job(type))).isEqualTo(new Suppressed("not_eligible"));
            assertThat(adapter.submissions).isEmpty();
        }

        @Test
        void suppressesWhenTheRecipientIsNoLongerActive() {
            when(directory.activeAddress(RECIPIENT)).thenReturn(Optional.empty());

            assertThat(service.deliver(job("assigned"))).isEqualTo(new Suppressed("recipient_inactive"));
            assertThat(adapter.submissions).isEmpty();
        }

        @Test
        void suppressesWhenTaskAccessWasRevoked() {
            when(taskApi.checkAccess(anyCollection())).thenReturn(Set.of());

            assertThat(service.deliver(job("overdue"))).isEqualTo(new Suppressed("access_revoked"));
            assertThat(adapter.submissions).isEmpty();
        }

        @Test
        void checksAccessForExactlyThisTaskAndRecipient() {
            service.deliver(job("assigned"));

            verify(taskApi).checkAccess(List.of(new AccessCheck(TASK_ID, RECIPIENT)));
        }

        @Test
        void retriesWithoutSendingWhenTheDirectoryIsUnavailable() {
            when(directory.activeAddress(RECIPIENT)).thenThrow(new DataAccessResourceFailureException("down"));

            EmailDeliveryResult result = service.deliver(job("assigned"));

            assertThat(result).isInstanceOf(Retry.class);
            assertThat(((Retry) result).code()).isEqualTo("dependency_unavailable");
            assertThat(adapter.submissions).isEmpty();
        }

        @Test
        void retriesWithoutSendingWhenTheTaskApiIsUnavailable() {
            when(taskApi.checkAccess(anyCollection()))
                    .thenThrow(new TaskApiUnavailableException("authorization check", new RuntimeException("timeout")));

            EmailDeliveryResult result = service.deliver(job("assigned"));

            assertThat(result).isInstanceOf(Retry.class);
            assertThat(((Retry) result).code()).isEqualTo("dependency_unavailable");
            assertThat(adapter.submissions).isEmpty();
        }

        @Test
        void doesNotCallTheTaskApiOnceThePolicyAlreadySuppresses() {
            policy.current = new EmailPolicy(false, EPOCH + 1);

            service.deliver(job("assigned"));

            verify(taskApi, never()).checkAccess(anyCollection());
        }
    }

    // ------------------------------------------------------------------ generic content and stable keys

    @Nested
    class MessagesAndKeys {

        @Test
        void sendsOnlyTheGenericTemplateAddressKeyAndAuthenticatedLink() {
            service.deliver(job("deadline_request_submitted"));

            EmailMessage message = adapter.submissions.getFirst();
            assertThat(message.template()).isEqualTo(EmailTemplate.DEADLINE_REQUEST_SUBMITTED);
            assertThat(message.recipientAddress()).isEqualTo(ADDRESS);
            assertThat(message.link()).isEqualTo(URI.create("http://localhost:8080/tasks/9007199254740993"));
            assertThat(message.idempotencyKey()).isEqualTo("email-" + WORK_ID);
        }

        @Test
        void mapsEveryEligibleNotificationTypeToItsTemplate() {
            for (EmailTemplate template : EmailTemplate.values()) {
                adapter.submissions.clear();
                service.deliver(job(template.notificationType()));
                assertThat(adapter.submissions).singleElement().extracting(EmailMessage::template).isEqualTo(template);
            }
        }

        @Test
        void keepsTheSameKeyAcrossRetriesAndRestarts() {
            adapter.next = message -> new SubmitOutcome.RetryableBeforeAcceptance("connect_refused");
            service.deliver(job("assigned", EPOCH, "pending", 1));
            service.deliver(job("assigned", EPOCH, "pending", 2));
            adapter.next = message -> new SubmitOutcome.Accepted("receipt-1");
            newService().deliver(job("assigned", EPOCH, "pending", 3));

            assertThat(adapter.submissions).extracting(EmailMessage::idempotencyKey)
                    .containsExactly("email-" + WORK_ID, "email-" + WORK_ID, "email-" + WORK_ID);
        }

        @Test
        void usesDistinctKeysForDistinctWork() {
            service.deliver(job("assigned"));
            service.deliver(new EmailJob(WORK_ID + 2, 78L, RECIPIENT, TASK_ID, "overdue", NOW, EPOCH, "pending", 1));

            assertThat(adapter.submissions).extracting(EmailMessage::idempotencyKey).doesNotHaveDuplicates();
        }
    }

    // ------------------------------------------------------------------ adapter outcomes

    @Nested
    class Outcomes {

        @Test
        void acceptanceIsSentWithTheProviderReceipt() {
            adapter.next = message -> new SubmitOutcome.Accepted("250 2.0.0 queued as 1F2E");

            assertThat(service.deliver(job("assigned"))).isEqualTo(new Sent("250 2.0.0 queued as 1F2E"));
        }

        static Stream<Arguments> backoff() {
            return Stream.of(
                    Arguments.of(1, Duration.ofSeconds(1)),
                    Arguments.of(2, Duration.ofSeconds(2)),
                    Arguments.of(3, Duration.ofSeconds(4)),
                    Arguments.of(6, Duration.ofSeconds(32)),
                    Arguments.of(7, Duration.ofSeconds(60)),
                    Arguments.of(9, Duration.ofSeconds(60)));
        }

        @ParameterizedTest(name = "attempt {0} retries after {1}")
        @MethodSource("backoff")
        void retriesFailuresBeforeAcceptanceWithBoundedBackoff(int attempt, Duration delay) {
            adapter.next = message -> new SubmitOutcome.RetryableBeforeAcceptance("connect_refused");

            assertThat(service.deliver(job("assigned", EPOCH, "pending", attempt)))
                    .isEqualTo(new Retry(NOW.plus(delay), "connect_refused"));
        }

        @Test
        void retainsAFailureAfterTenAttempts() {
            adapter.next = message -> new SubmitOutcome.RetryableBeforeAcceptance("connect_refused");

            assertThat(service.deliver(job("assigned", EPOCH, "pending", EmailDeliveryService.MAX_ATTEMPTS)))
                    .isEqualTo(new Failed("connect_refused"));
        }

        @Test
        void rejectionFailsWithoutRetry() {
            adapter.next = message -> new SubmitOutcome.Rejected("mailbox_unavailable");

            assertThat(service.deliver(job("assigned"))).isEqualTo(new Failed("mailbox_unavailable"));
            assertThat(adapter.submissions).hasSize(1);
        }

        @Test
        void anAmbiguousSubmissionIsUnknownNotRetryable() {
            adapter.next = message -> new SubmitOutcome.Unknown("timeout_after_data");

            assertThat(service.deliver(job("assigned"))).isEqualTo(new Unknown("timeout_after_data"));
        }

        @Test
        void anAdapterExceptionIsTreatedAsUnknown() {
            adapter.next = message -> {
                throw new IllegalStateException("connection reset after DATA");
            };

            EmailDeliveryResult result = service.deliver(job("assigned"));

            assertThat(result).isInstanceOf(Unknown.class);
            assertThat(((Unknown) result).code()).matches("[a-z][a-z_]{0,63}");
        }
    }

    // ------------------------------------------------------------------ no automatic replay of unknown

    @Nested
    class UnknownStates {

        @Test
        void neverResubmitsWorkWhoseEarlierSubmissionIsUnknown() {
            EmailDeliveryResult result = service.deliver(job("assigned", EPOCH, "unknown", 2));

            assertThat(result).isInstanceOf(Unknown.class);
            assertThat(adapter.submissions).isEmpty();
        }

        @Test
        void unknownWorkStaysUnknownEvenWhenEverythingElseWouldAllowSending() {
            adapter.next = message -> new SubmitOutcome.Unknown("timeout_after_data");
            EmailDeliveryResult first = service.deliver(job("assigned", EPOCH, "pending", 1));
            EmailDeliveryResult second = newService().deliver(job("assigned", EPOCH, "unknown", 2));

            assertThat(first).isInstanceOf(Unknown.class);
            assertThat(second).isInstanceOf(Unknown.class);
            assertThat(adapter.submissions).hasSize(1);
        }
    }

    // ------------------------------------------------------------------ capture-only adapter

    @Nested
    class CaptureAdapter {

        final JavaMailSender sender = mock(JavaMailSender.class);
        final CaptureSmtpEmailAdapter capture = new CaptureSmtpEmailAdapter(sender, "tasks@demo.invalid");

        EmailMessage to(String address) {
            return new EmailMessage("email-1", address, EmailTemplate.ASSIGNED, URI.create("http://localhost:8080/tasks/1"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"someone@gmail.com", "ops@software.de", "user@demo.invalid.evil.com"})
        void rejectsRealRecipientsWithoutConnecting(String address) {
            assertThat(capture.submit(to(address))).isEqualTo(new SubmitOutcome.Rejected("non_synthetic_recipient"));
            verify(sender, never()).send(any(MimeMessage.class));
            verify(sender, never()).createMimeMessage();
        }

        @ParameterizedTest
        @ValueSource(strings = {"assignee@demo.invalid", "user@mail.test", "user@example.com"})
        void acceptsSyntheticRecipients(String address) {
            when(sender.createMimeMessage()).thenReturn(new MimeMessage((Session) null));

            assertThat(capture.submit(to(address))).isInstanceOf(SubmitOutcome.Accepted.class);
        }
    }

    // ------------------------------------------------------------------ fakes

    /** A fake receiver: records each submission and answers with {@link #next}. */
    static final class FakeAdapter implements EmailAdapter {

        final List<EmailMessage> submissions = new ArrayList<>();
        Function<EmailMessage, SubmitOutcome> next = message -> new SubmitOutcome.Accepted("receipt-" + submissions.size());

        @Override
        public SubmitOutcome submit(EmailMessage message) {
            submissions.add(message);
            return next.apply(message);
        }
    }

    static final class MutablePolicy implements EmailPolicyStore {

        EmailPolicy current;

        MutablePolicy(EmailPolicy current) {
            this.current = current;
        }

        @Override
        public EmailPolicy current() {
            return current;
        }

        @Override
        public EmailPolicyHistory history() {
            return new EmailPolicyHistory(List.of(new Interval(current.epoch(), current.enabled(), NOW.minusSeconds(3600), null)));
        }
    }
}
