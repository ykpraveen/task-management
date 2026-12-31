package com.example.notifications.delivery;

import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;

/**
 * The local capture-only SMTP adapter (T095), the service's only email transport. It talks only to
 * the configured local capture server (no relay) and is reached only when the operator enabled email,
 * which is disabled by default. It accepts synthetic recipients only (domains {@code .invalid},
 * {@code .test}, {@code .example}, {@code example.com|net|org}); any other address is {@code Rejected
 * ("non_synthetic_recipient")} without connecting. Connection failures before the DATA phase are
 * {@code RetryableBeforeAcceptance}; failures after it are {@code Unknown}.
 */
public class CaptureSmtpEmailAdapter implements EmailAdapter {

    private static final Set<String> SYNTHETIC_TLDS = Set.of("invalid", "test", "example");
    private static final Set<String> SYNTHETIC_DOMAINS = Set.of("example.com", "example.net", "example.org");

    private final JavaMailSender sender;
    private final String from;

    public CaptureSmtpEmailAdapter(JavaMailSender sender, String from) {
        this.sender = sender;
        this.from = from;
    }

    @Override
    public SubmitOutcome submit(EmailMessage message) {
        if (!isSynthetic(message.recipientAddress())) {
            return new SubmitOutcome.Rejected("non_synthetic_recipient");
        }
        MimeMessage mime;
        try {
            mime = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mime, false, StandardCharsets.UTF_8.name());
            helper.setFrom(from);
            helper.setTo(message.recipientAddress());
            helper.setSubject(message.template().subject());
            helper.setText(message.template().body(message.link()), false);
            mime.setHeader("X-Delivery-Key", message.idempotencyKey());
        } catch (MessagingException | MailException e) {
            return new SubmitOutcome.Rejected("message_invalid");
        }
        try {
            sender.send(mime);
        } catch (MailAuthenticationException e) {
            return new SubmitOutcome.RetryableBeforeAcceptance("smtp_auth_failed");
        } catch (MailPreparationException | MailParseException e) {
            return new SubmitOutcome.Rejected("message_invalid");
        } catch (MailSendException e) {
            return classify(e);
        } catch (MailException e) {
            return new SubmitOutcome.Unknown("smtp_outcome_unknown");
        }
        return new SubmitOutcome.Accepted(receipt(mime, message));
    }

    /** Before the connection exists nothing can have been accepted; anything later is ambiguous. */
    private static SubmitOutcome classify(MailSendException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof UnknownHostException
                    || cause instanceof NoRouteToHostException) {
                return new SubmitOutcome.RetryableBeforeAcceptance("smtp_unreachable");
            }
            if (cause instanceof SendFailedException failed && failed.getInvalidAddresses() != null
                    && failed.getInvalidAddresses().length > 0) {
                return new SubmitOutcome.Rejected("recipient_rejected");
            }
            if (cause instanceof MessagingException m && m.getMessage() != null
                    && m.getMessage().startsWith("Couldn't connect to host")) {
                return new SubmitOutcome.RetryableBeforeAcceptance("smtp_unreachable");
            }
        }
        for (Exception failed : e.getFailedMessages().values()) {
            if (failed instanceof ConnectException || failed.getCause() instanceof ConnectException) {
                return new SubmitOutcome.RetryableBeforeAcceptance("smtp_unreachable");
            }
        }
        return new SubmitOutcome.Unknown("smtp_outcome_unknown");
    }

    private static String receipt(MimeMessage mime, EmailMessage message) {
        try {
            String id = mime.getMessageID();
            if (id != null && !id.isBlank() && id.length() <= 200) {
                return id;
            }
        } catch (MessagingException ignored) {
            // Fall through to the stable key.
        }
        return "accepted:" + message.idempotencyKey();
    }

    static boolean isSynthetic(String address) {
        try {
            InternetAddress parsed = new InternetAddress(address, true);
            String value = parsed.getAddress();
            int at = value.lastIndexOf('@');
            if (at < 1 || at == value.length() - 1) {
                return false;
            }
            String domain = value.substring(at + 1).toLowerCase(Locale.ROOT);
            String tld = domain.substring(domain.lastIndexOf('.') + 1);
            if (SYNTHETIC_TLDS.contains(tld)) {
                return true;
            }
            return SYNTHETIC_DOMAINS.stream().anyMatch(d -> domain.equals(d) || domain.endsWith("." + d));
        } catch (AddressException e) {
            return false;
        }
    }
}
