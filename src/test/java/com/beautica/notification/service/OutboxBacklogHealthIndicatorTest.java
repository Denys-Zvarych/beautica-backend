package com.beautica.notification.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("OutboxBacklogHealthIndicator — unit")
class OutboxBacklogHealthIndicatorTest {

    private static final Instant NOW = Instant.parse("2026-12-16T10:00:00Z");

    private final OutboxBacklogState state = new OutboxBacklogState();
    private final OutboxBacklogHealthIndicator indicator = new OutboxBacklogHealthIndicator(
            state, new OutboxBacklogMonitorProperties(true, 60_000, 0, 15, 5), Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    @DisplayName("no snapshot yet: UP")
    void should_beUp_when_noSnapshot() {
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    @DisplayName("stuck AND stale snapshot: DOWN")
    void should_beDown_when_snapshotStuckAndStale() {
        state.set(new OutboxBacklogState.Snapshot(NOW.minus(Duration.ofMinutes(6)), Duration.ofMinutes(20), true));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    @DisplayName("fresh OK snapshot: UP with no details")
    void should_beUpWithoutDetails_when_freshOkSnapshot() {
        state.set(new OutboxBacklogState.Snapshot(NOW.minusSeconds(30), Duration.ofMinutes(1), false));

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).isEmpty();
    }

    @Test
    @DisplayName("fresh STUCK snapshot: DOWN with no details")
    void should_beDown_when_freshStuckSnapshot() {
        state.set(new OutboxBacklogState.Snapshot(NOW.minusSeconds(30), Duration.ofMinutes(20), true));

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).isEmpty();
    }

    @Test
    @DisplayName("OK snapshot older than 5 min: DOWN (dead-man switch)")
    void should_beDown_when_snapshotStale() {
        state.set(new OutboxBacklogState.Snapshot(NOW.minusSeconds(5 * 60 + 1), null, false));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    @DisplayName("OK snapshot exactly 5 min old: still UP")
    void should_beUp_when_snapshotExactlyAtStaleLimit() {
        state.set(new OutboxBacklogState.Snapshot(NOW.minusSeconds(5 * 60), null, false));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }
}
