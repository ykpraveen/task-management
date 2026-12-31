package com.example.notifications.persistence;

import java.time.Instant;

/** How one leased delivery attempt ended; {@link DeliveryWorkRepository#complete} persists it. */
public sealed interface DeliveryOutcome {

    /** Accepted by the transport (not proof of receipt). */
    record Sent(String providerReceipt) implements DeliveryOutcome {
    }

    /** Back to {@code pending} at {@code availableAt}. */
    record Retry(Instant availableAt, String code) implements DeliveryOutcome {
    }

    /** Retained as a visible failure; only an operator replay sends it again. */
    record Failed(String code) implements DeliveryOutcome {
    }

    /** The transport may or may not have accepted it; never resent automatically. */
    record Unknown(String code) implements DeliveryOutcome {
    }

    /** Not sent and never will be. */
    record Suppressed(String reason) implements DeliveryOutcome {
    }
}
