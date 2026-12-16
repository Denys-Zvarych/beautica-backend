package com.beautica.notification.service;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/** Phase 668 D2 — latest backlog snapshot, written by {@link OutboxBacklogMonitor}, read by the health indicator. */
@Component
public class OutboxBacklogState {

    /** @param oldestAge {@code null} when no deliverable PENDING row exists */
    public record Snapshot(Instant checkedAt, Duration oldestAge, boolean stuck) {
    }

    private final AtomicReference<Snapshot> current = new AtomicReference<>();

    /** @return the latest snapshot, or {@code null} before the first computation (or with the monitor disabled) */
    public Snapshot get() {
        return current.get();
    }

    public void set(Snapshot snapshot) {
        current.set(snapshot);
    }
}
