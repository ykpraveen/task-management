package com.example.notifications.delivery;

/**
 * What an email adapter knows after one submission. SMTP acceptance is not mailbox delivery,
 * and {@link Unknown} (the provider may or may not have accepted it) is never resent automatically.
 */
public sealed interface SubmitOutcome {

    record Accepted(String providerReceipt) implements SubmitOutcome {
    }

    /** Failed before the provider could have accepted the message; safe to retry with the same key. */
    record RetryableBeforeAcceptance(String code) implements SubmitOutcome {
    }

    record Rejected(String code) implements SubmitOutcome {
    }

    record Unknown(String code) implements SubmitOutcome {
    }
}
