package com.beautica.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A {@link Clock} a test moves by hand ({@link #set}, {@link #advance}) — for expiry paths that a fixed clock
 * cannot reach in one context. Starts in UTC. {@link #withZone} returns a view in that zone over the SAME instant,
 * so moving the original (or any view) moves them all, and code that derives a local date from the clock (e.g.
 * {@code clock.withZone(KYIV)}) sees that zone's date. The shared instant is atomic: concurrency ITs read it from
 * worker threads.
 *
 * <p>Shared form of the private copies in {@code TelegramBotApiClientTest} / {@code CloudflareCachePurgerTest}
 * (not yet rewired onto this one).
 */
public final class MutableTestClock extends Clock {

    private final AtomicReference<Instant> now;
    private final ZoneId zone;

    public MutableTestClock(Instant now) {
        this(new AtomicReference<>(Objects.requireNonNull(now, "now")), ZoneOffset.UTC);
    }

    private MutableTestClock(AtomicReference<Instant> now, ZoneId zone) {
        this.now = now;
        this.zone = zone;
    }

    public void set(Instant instant) {
        now.set(Objects.requireNonNull(instant, "instant"));
    }

    public void advance(Duration by) {
        now.updateAndGet(instant -> instant.plus(by));
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId other) {
        return new MutableTestClock(now, Objects.requireNonNull(other, "zone"));
    }

    @Override
    public Instant instant() {
        return now.get();
    }
}
