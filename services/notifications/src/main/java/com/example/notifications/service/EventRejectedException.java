package com.example.notifications.service;

/**
 * An event that must become a visible failure rather than be acknowledged
 * (contracts/delivery.md): nothing was written for it.
 */
public class EventRejectedException extends RuntimeException {

    public enum Reason {
        /** The same event ID arrived before with a different payload. */
        PAYLOAD_CONFLICT,
        /** Unsupported schema version or a malformed envelope. */
        INVALID_ENVELOPE
    }

    private final Reason reason;

    public EventRejectedException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
