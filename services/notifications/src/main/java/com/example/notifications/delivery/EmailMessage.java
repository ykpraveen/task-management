package com.example.notifications.delivery;

import java.net.URI;
import java.util.Objects;

/**
 * Everything the adapter receives (contracts/delivery.md): a stable idempotency key, the
 * recipient address from identity management, a generic template and the authenticated link.
 */
public record EmailMessage(String idempotencyKey, String recipientAddress, EmailTemplate template, URI link) {

    public EmailMessage {
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        Objects.requireNonNull(recipientAddress, "recipientAddress");
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(link, "link");
    }
}
