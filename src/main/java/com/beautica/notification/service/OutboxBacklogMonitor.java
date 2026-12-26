package com.beautica.notification.service;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.notification.repository.NotificationOutboxRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Phase 668 D2/D3/D5/D6 — every interval, measures how long the oldest deliverable PENDING outbox row has waited,
 * publishes it to {@link OutboxBacklogState} and raises one Sentry ERROR ({@code outbox / backlog_stuck}) on the
 * OK to STUCK transition, re-emitting at most once per {@link #REALERT_COOLDOWN} while stuck. The cooldown timestamp
 * survives recovery (flap guard). Single instance, no ShedLock.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "app.outbox-backlog-monitor", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class OutboxBacklogMonitor {

    static final Duration REALERT_COOLDOWN = Duration.ofMinutes(60);
    private static final int QUERY_TIMEOUT_SECONDS = 5;

    private final OutboxBacklogMonitorProperties properties;
    private final NotificationOutboxRepository repository;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final OutboxBacklogState state;

    private boolean stuck;
    private Instant lastAlertAt;

    public OutboxBacklogMonitor(OutboxBacklogMonitorProperties properties, NotificationOutboxRepository repository,
                                PlatformTransactionManager transactionManager, Clock clock,
                                OutboxBacklogState state) {
        this.properties = properties;
        this.repository = repository;
        this.clock = clock;
        this.state = state;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setReadOnly(true);
        this.transactionTemplate.setTimeout(QUERY_TIMEOUT_SECONDS);
    }

    @Scheduled(fixedDelayString = "${app.outbox-backlog-monitor.interval-ms:60000}",
            initialDelayString = "${app.outbox-backlog-monitor.initial-delay-ms:120000}")
    void check() {
        Optional<Instant> oldest;
        try {
            oldest = transactionTemplate.execute(status -> repository.findOldestEligiblePendingAt());
        } catch (RuntimeException e) {
            log.warn("Outbox backlog check failed: {} sqlstate={}", e.getClass().getSimpleName(), sqlState(e));
            return;
        }
        record(oldest == null ? Optional.empty() : oldest, clock.instant());
    }

    synchronized void record(Optional<Instant> oldest, Instant now) {
        Duration age = oldest.map(at -> Duration.between(at, now)).orElse(null);
        boolean nowStuck = age != null && age.compareTo(Duration.ofMinutes(properties.stuckAfterMinutes())) >= 0;
        if (nowStuck) {
            alertIfDue(age, now);
        } else if (stuck) {
            log.warn("outbox backlog recovered oldest_age_s={}", age == null ? 0 : age.toSeconds());
        }
        stuck = nowStuck;
        state.set(new OutboxBacklogState.Snapshot(now, age, nowStuck));
    }

    private void alertIfDue(Duration age, Instant now) {
        boolean due = lastAlertAt == null || Duration.between(lastAlertAt, now).compareTo(REALERT_COOLDOWN) >= 0;
        if (!due) {
            return;
        }
        lastAlertAt = now;
        ExternalCallFailure.of("outbox", "drain").reason("backlog_stuck")
                .detail("oldest_age_s=" + age.toSeconds()
                        + " stuck_after_s=" + Duration.ofMinutes(properties.stuckAfterMinutes()).toSeconds())
                .log(log);
    }

    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof java.sql.SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return "-";
    }
}
