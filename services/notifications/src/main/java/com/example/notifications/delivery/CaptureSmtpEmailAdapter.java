package com.example.notifications.delivery;

import org.springframework.mail.javamail.JavaMailSender;

/**
 * The local capture-only SMTP adapter (T095), enabled only with the {@code email-capture}
 * profile. It accepts synthetic recipients only (domains {@code .invalid}, {@code .test},
 * {@code .example}, {@code example.com|net|org}); any other address is {@code Rejected
 * ("non_synthetic_recipient")} without connecting. Connection failures before the DATA phase are
 * {@code RetryableBeforeAcceptance}; failures after it are {@code Unknown}.
 */
public class CaptureSmtpEmailAdapter implements EmailAdapter {

    private final JavaMailSender sender;
    private final String from;

    public CaptureSmtpEmailAdapter(JavaMailSender sender, String from) {
        this.sender = sender;
        this.from = from;
    }

    @Override
    public SubmitOutcome submit(EmailMessage message) {
        throw new UnsupportedOperationException("T095: capture SMTP adapter");
    }
}
