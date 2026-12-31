package com.example.notifications.delivery;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * Persisted policy intervals (data-model.md, DeliveryPolicy), so catch-up decides by the source
 * event's time, not the worker's processing time.
 */
public record EmailPolicyHistory(List<Interval> intervals) {

    public EmailPolicyHistory {
        intervals = List.copyOf(intervals);
    }

    /** One epoch: from {@code from} (inclusive) until {@code until} (exclusive; null while current). */
    public record Interval(long epoch, boolean enabled, Instant from, Instant until) {

        public Interval {
            Objects.requireNonNull(from, "from");
        }

        boolean contains(Instant at) {
            return !at.isBefore(from) && (until == null || at.isBefore(until));
        }
    }

    /** The epoch in which email was enabled at {@code occurredAt}; empty if email was disabled then. */
    public OptionalLong enabledEpochAt(Instant occurredAt) {
        Objects.requireNonNull(occurredAt, "occurredAt");
        // The newest matching interval wins should two ever touch at a boundary.
        Interval match = null;
        for (Interval interval : intervals) {
            if (interval.contains(occurredAt) && (match == null || interval.epoch() > match.epoch())) {
                match = interval;
            }
        }
        return match != null && match.enabled() ? OptionalLong.of(match.epoch()) : OptionalLong.empty();
    }
}
