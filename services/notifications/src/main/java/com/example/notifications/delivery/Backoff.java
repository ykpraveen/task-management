package com.example.notifications.delivery;

import java.time.Duration;

/** Bounded exponential retry delay (contracts/delivery.md): {@code min(2^(attempt-1) s, 60 s)}. */
public final class Backoff {

    public static final Duration MAX_DELAY = Duration.ofSeconds(60);

    private Backoff() {
    }

    /** The delay after failed attempt number {@code attempt} (1-based). */
    public static Duration after(int attempt) {
        int exponent = Math.max(0, attempt - 1);
        return exponent >= 6 ? MAX_DELAY : Duration.ofSeconds(Math.min(1L << exponent, MAX_DELAY.toSeconds()));
    }
}
