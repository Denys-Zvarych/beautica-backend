package com.beautica.common.observability;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Phase 667 (REL-30) — thresholds of the in-app Postgres slow-write probe ({@link DbLatencyMonitor}).
 *
 * @param enabled                master switch (false in the test profile)
 * @param intervalMs             delay between probe runs
 * @param initialDelayMs         delay before the first run (skips boot warm-up and Flyway)
 * @param commitSlowMs           a probe whose total time reaches this is slow; 0 marks every sample slow (fire drill)
 * @param window                 number of latest samples judged together
 * @param trips                  slow samples within {@code window} that raise the alert
 * @param checkpointSyncAlertMs  average checkpoint sync time (ms) that raises the checkpoint alert
 * @param recoveryProbes         consecutive healthy samples that end the degraded state
 * @param sentryCronSlug         optional Sentry Cron monitor slug (B2); blank sends nothing
 * @param volumeSizeMb           size (MB) of the Postgres volume, config not discovered (phase 670); 0 turns the
 *                               daily database-size check off
 * @param dbSizeAlertPercent     share of {@code volumeSizeMb} (percent) at which the size alert is raised
 */
@Validated
@ConfigurationProperties(prefix = "app.db-latency-monitor")
public record DbLatencyMonitorProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("60000") @Min(10000) long intervalMs,
        @DefaultValue("120000") @Min(0) long initialDelayMs,
        @DefaultValue("1000") @Min(0) long commitSlowMs,
        @DefaultValue("5") @Min(1) int window,
        @DefaultValue("3") @Min(1) int trips,
        @DefaultValue("5000") @Min(1) long checkpointSyncAlertMs,
        @DefaultValue("10") @Min(1) int recoveryProbes,
        @DefaultValue("") @Pattern(regexp = "^$|^[a-z0-9_-]{1,50}$") String sentryCronSlug,
        @DefaultValue("5120") @Min(0) @Max(16_777_216) long volumeSizeMb,
        @DefaultValue("70") @Min(1) @Max(100) int dbSizeAlertPercent) {

    /** Bean Validation hook: the alert cannot need more slow samples than the window holds. */
    @AssertTrue(message = "trips must not exceed window")
    public boolean isTripsWithinWindow() {
        return trips <= window;
    }
}
