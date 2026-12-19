package com.example.notifications.taskapi;

/** The task API answered 409: the claim token is not the current one or the lease expired. */
public class StaleClaimException extends RuntimeException {

    public StaleClaimException(long eventId) {
        super("stale claim for event " + eventId);
    }
}
