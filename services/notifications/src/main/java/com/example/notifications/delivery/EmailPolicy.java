package com.example.notifications.delivery;

/** The current global email policy: disabled by default; {@code epoch} only ever increases. */
public record EmailPolicy(boolean enabled, long epoch) {
}
