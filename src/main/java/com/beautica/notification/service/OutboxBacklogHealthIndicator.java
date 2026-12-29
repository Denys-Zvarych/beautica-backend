package com.beautica.notification.service;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Phase 668 D1/D2/D4 — contributor {@code outboxBacklog} of the root health. Reads only the in-memory snapshot (the
 * endpoint is unauthenticated, so it must never reach the DB). DOWN when the backlog is STUCK or the snapshot is
 * older than {@code stale-after-minutes} (dead-man switch); no snapshot yet (boot / monitor disabled) is UP. No details.
 * Unconditional so the {@code deploy} group's {@code exclude: outboxBacklog} always resolves.
 */
@Component
public class OutboxBacklogHealthIndicator implements HealthIndicator {

    private final OutboxBacklogState state;
    private final OutboxBacklogMonitorProperties properties;
    private final Clock clock;

    public OutboxBacklogHealthIndicator(OutboxBacklogState state, OutboxBacklogMonitorProperties properties,
                                        Clock clock) {
        this.state = state;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public Health health() {
        OutboxBacklogState.Snapshot snapshot = state.get();
        if (snapshot == null) {
            return Health.up().build();
        }
        Instant now = clock.instant();
        boolean stale = Duration.between(snapshot.checkedAt(), now)
                .compareTo(Duration.ofMinutes(properties.staleAfterMinutes())) > 0;
        return stale || snapshot.stuck() ? Health.down().build() : Health.up().build();
    }
}
