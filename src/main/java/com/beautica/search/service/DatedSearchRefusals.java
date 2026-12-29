package com.beautica.search.service;

import com.beautica.common.observability.ExternalCallFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Makes the 503 of dated search visible (phase 757 D16); called at every {@code SearchBusyException}. Each reason
 * writes at most one WARN per {@link #LOG_INTERVAL}, carrying how many were held back since the previous one (the
 * method of {@code RateLimitRefusals}). {@value #ALERT_THRESHOLD} refusals inside a fixed window of
 * {@link #ALERT_WINDOW} raise one ERROR line, so one Sentry event, at most one per {@link #REALERT_COOLDOWN}.
 * {@link Reason#ACCOUNT_FULL} does not count towards it: one account can cause it alone and harms nobody else.
 * Never the account, the text or the days.
 */
@Component
public class DatedSearchRefusals {

    static final Duration LOG_INTERVAL = Duration.ofSeconds(60);
    static final Duration ALERT_WINDOW = Duration.ofMinutes(10);
    static final int ALERT_THRESHOLD = 30;
    static final Duration REALERT_COOLDOWN = Duration.ofMinutes(60);
    private static final long NEVER = Long.MIN_VALUE;
    private static final Logger log = LoggerFactory.getLogger(DatedSearchRefusals.class);

    /** Why a dated search was answered with 503. */
    public enum Reason { ACCOUNT_FULL, APP_FULL, WAIT_OVER, INTERRUPTED, NO_CONNECTION, TIMEOUT }

    private record LogState(AtomicLong lastLoggedMillis, AtomicLong suppressed) {
    }

    private final Clock clock;
    private final Map<Reason, LogState> states = new EnumMap<>(Reason.class);
    private long windowStartMillis = NEVER;
    private int refusalsInWindow;
    private long lastAlertMillis = NEVER;

    public DatedSearchRefusals(Clock clock) {
        this.clock = clock;
        for (Reason reason : Reason.values()) {
            states.put(reason, new LogState(new AtomicLong(NEVER), new AtomicLong()));
        }
    }

    public void record(Reason reason) {
        long now = clock.millis();
        warn(reason, now);
        if (reason != Reason.ACCOUNT_FULL && alertDue(now)) {
            ExternalCallFailure.of("search", "dated").reason("dated_busy").log(log);
        }
    }

    /** The refusals of {@link DatedSearchGate}, which knows no Spring or search types. */
    public void gateRefused(DatedSearchGate.Refusal refusal) {
        record(switch (refusal) {
            case ACCOUNT_FULL -> Reason.ACCOUNT_FULL;
            case APP_FULL -> Reason.APP_FULL;
            case WAIT_OVER -> Reason.WAIT_OVER;
            case INTERRUPTED -> Reason.INTERRUPTED;
        });
    }

    private void warn(Reason reason, long now) {
        LogState state = states.get(reason);
        long last = state.lastLoggedMillis().get();
        boolean due = last == NEVER || now - last >= LOG_INTERVAL.toMillis();
        if (due && state.lastLoggedMillis().compareAndSet(last, now)) {
            log.warn("dated_search_refused reason={} suppressed={}",
                    reason.name().toLowerCase(Locale.ROOT), state.suppressed().getAndSet(0));
        } else {
            state.suppressed().incrementAndGet();
        }
    }

    /** Counts one refusal; true when its window holds {@value #ALERT_THRESHOLD} or more and no alert is recent. */
    private synchronized boolean alertDue(long now) {
        if (windowStartMillis == NEVER || now - windowStartMillis >= ALERT_WINDOW.toMillis()) {
            windowStartMillis = now;
            refusalsInWindow = 0;
        }
        boolean due = ++refusalsInWindow >= ALERT_THRESHOLD
                && (lastAlertMillis == NEVER || now - lastAlertMillis >= REALERT_COOLDOWN.toMillis());
        if (due) {
            lastAlertMillis = now;
        }
        return due;
    }
}
