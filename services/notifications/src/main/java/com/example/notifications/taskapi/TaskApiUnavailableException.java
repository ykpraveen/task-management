package com.example.notifications.taskapi;

/**
 * The task API could not answer within its deadline: connect failure, five-second timeout,
 * 5xx or 429. Callers fail closed (public reads answer 503) and leave durable work for retry.
 * The message names the operation only; never the URL query, a token or a response body.
 */
public class TaskApiUnavailableException extends RuntimeException {

    public TaskApiUnavailableException(String operation, Throwable cause) {
        super("task API unavailable: " + operation, cause);
    }
}
