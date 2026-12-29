package com.beautica.auth.filter;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * B687 (B-E6) — makes a bucket refusal visible (CGNAT watch) without letting it flood the log: every refusal is counted
 * on {@value #METRIC}, and each bucket writes at most one INFO line per {@link #LOG_INTERVAL}, carrying how many were
 * swallowed since the previous one. The bucket name only, never the IP.
 */
@Component
public class RateLimitRefusals {

    static final String METRIC = "auth.rate_limited";
    static final Duration LOG_INTERVAL = Duration.ofSeconds(60);
    private static final long NEVER = Long.MIN_VALUE;
    private static final Logger log = LoggerFactory.getLogger(RateLimitRefusals.class);

    private record LogState(AtomicLong lastLoggedMillis, AtomicLong suppressed) {
    }

    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final Map<String, LogState> states = new ConcurrentHashMap<>();

    RateLimitRefusals(MeterRegistry meterRegistry, Clock clock) {
        this.meterRegistry = meterRegistry;
        this.clock = clock;
    }

    /** @param bucket a fixed bucket name (never request data: it is a metric tag) */
    public void record(String bucket) {
        meterRegistry.counter(METRIC, "bucket", bucket).increment();
        LogState state = states.computeIfAbsent(bucket, b -> new LogState(new AtomicLong(NEVER), new AtomicLong()));
        long now = clock.millis();
        long last = state.lastLoggedMillis().get();
        boolean due = last == NEVER || now - last >= LOG_INTERVAL.toMillis();
        if (due && state.lastLoggedMillis().compareAndSet(last, now)) {
            log.info("rate_limited bucket={} suppressed={}", bucket, state.suppressed().getAndSet(0));
        } else {
            state.suppressed().incrementAndGet();
        }
    }
}
