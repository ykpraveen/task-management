package com.example.tasks.domain;

import java.util.Locale;

/**
 * Attachment lifecycle; wire and column values are `staging|ready|failed`. Only READY is visible.
 * FAILED means the staged object has been deleted; a STAGING row may still have an object.
 */
public enum AttachmentState {
    STAGING, READY, FAILED;

    public String wireValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Parses a wire value; returns null for anything outside the closed set. */
    public static AttachmentState fromWire(String value) {
        for (AttachmentState state : values()) {
            if (state.wireValue().equals(value)) {
                return state;
            }
        }
        return null;
    }
}
