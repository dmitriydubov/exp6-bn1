package com.example.billing.adapter.web;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Mutable UTC Clock bean for deterministic time control in integration tests.
 */
public final class MutableTestClock extends Clock {

    public static final Instant T0 = Instant.parse("2027-03-10T12:00:00Z");

    private final AtomicReference<Instant> current = new AtomicReference<>(T0);

    public void setInstant(Instant instant) {
        current.set(instant);
    }

    public void reset() {
        current.set(T0);
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }

    @Override
    public Instant instant() {
        return current.get();
    }
}
