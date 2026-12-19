package com.example.notifications.delivery;

import java.time.Instant;

/** The new state of an email DeliveryWork after one delivery attempt; the worker persists it. */
public sealed interface EmailDeliveryResult {

    record Sent(String providerReceipt) implements EmailDeliveryResult {
    }

    record Retry(Instant availableAt, String code) implements EmailDeliveryResult {
    }

    record Failed(String code) implements EmailDeliveryResult {
    }

    /** Requires investigation; never resent automatically. */
    record Unknown(String code) implements EmailDeliveryResult {
    }

    /** Not sent and never will be: policy, access, activity or eligibility no longer allow it. */
    record Suppressed(String reason) implements EmailDeliveryResult {
    }
}
