package com.beautica.common.observability;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.BooleanSupplier;

/**
 * Phase 795 (D4, REL-45) — when did a watched job last finish. The time is kept in {@code watch_state} (row
 * {@code job:<name>}), so a deploy does not restart the clock. A job registers itself when its bean is built: a job
 * that is switched off and has no bean is not listed. A listed job without a row gets one with the time of this start.
 */
@Slf4j
@Component
public class JobHeartbeats {

    private static final String ROW_PREFIX = "job:";

    /** One listed job; {@code lastOkAt} is its last recorded run, or the start that first listed it. */
    public record Beat(String job, Duration limit, Instant lastOkAt) {
    }

    private final WatchState watchState;
    private final Clock clock;
    private final Instant startedAt;
    private final Map<String, Duration> limits = new ConcurrentSkipListMap<>();

    public JobHeartbeats(WatchState watchState, Clock clock) {
        this.watchState = watchState;
        this.clock = clock;
        this.startedAt = clock.instant();
    }

    public void register(String job, Duration limit) {
        limits.put(job, limit);
    }

    /** Runs {@code body} and records its normal return; a run that throws is not recorded. */
    public void run(String job, Runnable body) {
        runReporting(job, () -> {
            body.run();
            return true;
        });
    }

    /**
     * As {@link #run}, for a job that says itself whether the run was a finished one: a run whose {@code body} returns
     * {@code false} (a part of it failed, or it only skipped the night, D15) is not recorded.
     */
    public void runReporting(String job, BooleanSupplier body) {
        if (!body.getAsBoolean()) {
            return;
        }
        try {
            watchState.countOk(ROW_PREFIX + job, clock.instant());
        } catch (RuntimeException e) {
            log.warn("job heartbeat not stored job={} error={}", job, e.getClass().getSimpleName());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void createMissing() {
        try {
            limits.keySet().forEach(job -> watchState.createIfMissing(ROW_PREFIX + job, startedAt));
        } catch (RuntimeException e) {
            log.warn("job heartbeat rows not created error={}", e.getClass().getSimpleName());
        }
    }

    /** Every listed job, by name; a failed read throws. */
    public List<Beat> read() {
        List<Beat> beats = new ArrayList<>();
        limits.forEach((job, limit) -> {
            String row = ROW_PREFIX + job;
            watchState.createIfMissing(row, startedAt);
            Instant lastOk = watchState.row(row).map(WatchState.Row::lastOkAt).orElse(startedAt);
            beats.add(new Beat(job, limit, lastOk));
        });
        return beats;
    }
}
