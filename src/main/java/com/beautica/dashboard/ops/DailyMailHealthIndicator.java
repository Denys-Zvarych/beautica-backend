package com.beautica.dashboard.ops;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.stereotype.Component;

/**
 * Phase 795 (D6) — contributor {@code dailyMail}. Its bad answer is a status of its own, {@value #STALE_CODE}: the
 * group {@code daily} maps it to 503, the root health orders it last (so it stays UP) and the group {@code deploy}
 * excludes it. Memory only, no details.
 */
@Component
public class DailyMailHealthIndicator implements HealthIndicator {

    static final String STALE_CODE = "STALE";
    private static final Status STALE = new Status(STALE_CODE);

    private final DailyMailState state;

    public DailyMailHealthIndicator(DailyMailState state) {
        this.state = state;
    }

    @Override
    public Health health() {
        return state.isStale() ? Health.status(STALE).build() : Health.up().build();
    }
}
