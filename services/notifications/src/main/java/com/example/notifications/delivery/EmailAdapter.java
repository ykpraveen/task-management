package com.example.notifications.delivery;

/** A replaceable email transport. Implementations classify every result as a {@link SubmitOutcome}. */
public interface EmailAdapter {

    SubmitOutcome submit(EmailMessage message);
}
