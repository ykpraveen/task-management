package com.example.notifications.worker;

import com.example.notifications.persistence.DeliveryOutcome;
import com.example.notifications.persistence.DeliveryWork;

/**
 * Sends one leased DeliveryWork row of {@link #channel()}. The worker leases only channels that
 * have a handler, so work for a channel without one stays durably pending.
 */
public interface DeliveryChannelHandler {

    /** {@code realtime_hint} or {@code email}. */
    String channel();

    /** One attempt; must not throw for expected transport failures but return an outcome. */
    DeliveryOutcome deliver(DeliveryWork work);
}
