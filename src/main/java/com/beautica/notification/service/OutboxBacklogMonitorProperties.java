package com.beautica.notification.service;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Phase 668 — knobs of {@link OutboxBacklogMonitor} and {@link OutboxBacklogHealthIndicator}.
 *
 * @param enabled           kill switch (bean gate on the monitor only; the state and indicator are unconditional)
 * @param intervalMs        fixed delay between snapshot computations
 * @param initialDelayMs    delay before the first computation
 * @param stuckAfterMinutes age of the oldest deliverable PENDING row at which the backlog counts as STUCK
 * @param staleAfterMinutes snapshot age after which the indicator reports DOWN (dead-man switch)
 */
@Validated
@ConfigurationProperties("app.outbox-backlog-monitor")
public record OutboxBacklogMonitorProperties(
        boolean enabled,
        @Min(10_000) long intervalMs,
        @Min(0) long initialDelayMs,
        @Min(1) int stuckAfterMinutes,
        @Min(2) int staleAfterMinutes
) {

    private static final long MILLIS_PER_MINUTE = 60_000L;

    @AssertTrue(message = "stale-after-minutes must exceed interval-ms")
    public boolean isStaleAfterExceedsInterval() {
        return staleAfterMinutes * MILLIS_PER_MINUTE > intervalMs;
    }
}
