package com.beautica.common.observability;

import com.beautica.common.observability.DbLatencyProbe.CheckpointCounters;
import com.beautica.common.observability.DbLatencyProbe.ProbeSample;
import io.sentry.CheckIn;
import io.sentry.CheckInStatus;
import io.sentry.Sentry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Phase 667 (REL-30) — once a minute times a 1-row write+commit ({@link DbLatencyProbe}) and the checkpoint sync time;
 * a slow disk raises one ERROR through {@link ExternalCallFailure} ({@code service=postgres}), which Sentry turns into
 * the "new issue" e-mail. State is in memory (single instance, no ShedLock); a restart re-arms the window.
 *
 * <p>State machine: OK -> DEGRADED when {@code trips} of the last {@code window} samples are slow (one ERROR, then at
 * most one per {@value #REALERT_MINUTES} min); DEGRADED -> OK after {@code recoveryProbes} healthy samples in a row
 * (WARN only). One INFO summary per hour. {@code detail} carries numbers only.
 */
@Component
@ConditionalOnProperty(prefix = "app.db-latency-monitor", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DbLatencyMonitor {

    private static final Logger log = LoggerFactory.getLogger(DbLatencyMonitor.class);

    static final String SERVICE = "postgres";
    static final String REASON_SLOW_COMMIT = "slow_commit";
    static final String REASON_SLOW_CHECKPOINT = "slow_checkpoint_sync";
    static final String REASON_PROBE_FAILED = "probe_failed";
    static final String REASON_DB_SIZE_HIGH = "db_size_high";
    static final Duration SIZE_CHECK_EVERY = Duration.ofHours(24);
    private static final long BYTES_PER_MB = 1_048_576L;
    static final long REALERT_MINUTES = 60;
    private static final Duration REALERT = Duration.ofMinutes(REALERT_MINUTES);
    static final int CHECKPOINTER_UNREADABLE_LIMIT = 3;
    static final Duration CHECKPOINTER_REARM = Duration.ofMinutes(60);
    static final String PROBE_THREAD_NAME = "db-latency-probe";
    private static final Duration SUMMARY_EVERY = Duration.ofHours(1);

    private final DbLatencyMonitorProperties props;
    private final DbLatencyProbe probe;
    private final Clock clock;
    private final Consumer<CheckIn> checkInSender;
    private final Executor executor;
    private final AtomicBoolean inFlight = new AtomicBoolean();

    private final Deque<ProbeSample> recent = new ArrayDeque<>();
    private boolean degraded;
    private int healthyStreak;
    private Instant lastCommitAlert;
    private Instant lastCheckpointAlert;
    private boolean checkpointerActive = true;
    private Instant checkpointerOffUntil;
    private int checkpointerUnreadableStreak;
    private CheckpointCounters previousCounters;
    private Double lastAvgSyncMs;
    private Instant summaryStart;
    private final List<ProbeSample> hourSamples = new ArrayList<>();
    private int hourSlow;
    private Instant lastSizeCheck;
    private Long lastDbSizeMb;

    @Autowired
    public DbLatencyMonitor(DbLatencyMonitorProperties props, DbLatencyProbe probe, Clock clock) {
        this(props, probe, clock, Sentry::captureCheckIn, newProbeExecutor());
    }

    DbLatencyMonitor(DbLatencyMonitorProperties props, DbLatencyProbe probe, Clock clock,
                     Consumer<CheckIn> checkInSender, Executor executor) {
        this.executor = executor;
        this.props = props;
        this.probe = probe;
        this.clock = clock;
        this.checkInSender = checkInSender;
    }

    private static ExecutorService newProbeExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, PROBE_THREAD_NAME);
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void shutdown() {
        if (executor instanceof ExecutorService service) {
            service.shutdownNow();
        }
    }

    @Scheduled(fixedDelayString = "${app.db-latency-monitor.interval-ms:60000}",
            initialDelayString = "${app.db-latency-monitor.initial-delay-ms:120000}")
    public void evaluate() {
        if (!inFlight.compareAndSet(false, true)) {
            log.debug("db-probe previous run still in flight, tick skipped");
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    runProbe();
                } catch (RuntimeException e) {
                    log.warn("db-probe run failed: {}", e.getClass().getSimpleName());
                } finally {
                    inFlight.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            inFlight.set(false);
            log.debug("db-probe executor shut down, tick skipped");
        }
    }

    private void runProbe() {
        ProbeSample sample = probe.writeProbe();
        Instant now = clock.instant();
        Optional<CheckpointCounters> counters = checkpointerDue(now) ? probe.readCheckpointer() : Optional.empty();
        record(sample, counters, now);
        if (sizeCheckDue(now)) {
            recordDbSize(probe.readDatabaseSizeBytes(), now);
        }
        sendCheckIn();
    }

    /** Test seam (same shape as {@code OtpFunnelMonitor.record}); counters are ignored while signal 2 is off. */
    synchronized void record(ProbeSample sample, Optional<CheckpointCounters> counters, Instant now) {
        recordCommitSignal(sample, now);
        if (checkpointerDue(now)) {
            recordCheckpointSignal(counters, now);
        }
        recordSummary(sample, now);
    }

    /** Phase 670: true when the size check is on and none ran yet or the last one is at least 24 h old. */
    private synchronized boolean sizeCheckDue(Instant now) {
        return props.volumeSizeMb() > 0
                && (lastSizeCheck == null || !now.isBefore(lastSizeCheck.plus(SIZE_CHECK_EVERY)));
    }

    /** Test seam: a failed (empty) read still starts the 24 h wait; the size alert has no state of its own. */
    synchronized void recordDbSize(OptionalLong bytes, Instant now) {
        lastSizeCheck = now;
        if (props.volumeSizeMb() <= 0) {
            return;
        }
        if (bytes.isEmpty()) {
            return;
        }
        long dbMb = bytes.getAsLong() / BYTES_PER_MB;
        lastDbSizeMb = dbMb;
        long pct = bytes.getAsLong() * 100 / (props.volumeSizeMb() * BYTES_PER_MB);
        if (pct >= props.dbSizeAlertPercent()) {
            String detail = "db_mb=" + dbMb + " volume_mb=" + props.volumeSizeMb() + " pct=" + pct;
            ExternalCallFailure.of(SERVICE, "db_size").reason(REASON_DB_SIZE_HIGH).detail(detail).log(log);
        }
    }

    synchronized boolean isDegraded() {
        return degraded;
    }

    /** Signal 2 is off for {@link #CHECKPOINTER_REARM} after repeated unreadable reads, then re-arms (idempotent). */
    private synchronized boolean checkpointerDue(Instant now) {
        if (!checkpointerActive && !now.isBefore(checkpointerOffUntil)) {
            checkpointerActive = true;
            checkpointerUnreadableStreak = 0;
        }
        return checkpointerActive;
    }

    private synchronized void sendCheckIn() {
        String slug = props.sentryCronSlug();
        if (slug == null || slug.isBlank()) {
            return;
        }
        checkInSender.accept(new CheckIn(slug, degraded ? CheckInStatus.ERROR : CheckInStatus.OK));
    }

    private boolean isSlow(ProbeSample s) {
        return s.failed() || s.totalMs() >= props.commitSlowMs();
    }

    private void recordCommitSignal(ProbeSample sample, Instant now) {
        recent.addLast(sample);
        while (recent.size() > props.window()) {
            recent.removeFirst();
        }
        long slow = recent.stream().filter(this::isSlow).count();
        if (degraded) {
            healthyStreak = isSlow(sample) ? 0 : healthyStreak + 1;
            if (healthyStreak >= props.recoveryProbes()) {
                degraded = false;
                healthyStreak = 0;
                recent.clear();
                log.warn("db-probe recovered: {} healthy samples in a row", props.recoveryProbes());
                return;
            }
        }
        if (slow >= props.trips()) {
            boolean justDegraded = !degraded;
            if (justDegraded) {
                degraded = true;
                healthyStreak = 0;
            }
            if (lastCommitAlert == null || !now.isBefore(lastCommitAlert.plus(REALERT))) {
                lastCommitAlert = now;
                raiseCommitAlert(slow);
            } else if (justDegraded) {
                log.warn("db-probe degraded again within cooldown, alert suppressed slow={}/{}", slow, props.window());
            }
        }
    }

    private void raiseCommitAlert(long slow) {
        ProbeSample worst = recent.stream().max(Comparator.comparingLong(ProbeSample::totalMs)).orElseThrow();
        long failedCount = recent.stream().filter(ProbeSample::failed).count();
        String reason = failedCount > 0 ? REASON_PROBE_FAILED : REASON_SLOW_COMMIT;
        String detail = "slow=" + slow + "/" + props.window() + " failed=" + failedCount
                + " p_max_ms=" + worst.totalMs() + " acquire_ms=" + worst.acquireMs()
                + " exec_ms=" + worst.execMs() + " commit_ms=" + worst.commitMs();
        ExternalCallFailure.of(SERVICE, "write_probe").reason(reason).detail(detail).log(log);
    }

    private void recordCheckpointSignal(Optional<CheckpointCounters> counters, Instant now) {
        if (counters.isEmpty()) {
            checkpointerUnreadableStreak++;
            if (checkpointerUnreadableStreak >= CHECKPOINTER_UNREADABLE_LIMIT) {
                checkpointerActive = false;
                checkpointerOffUntil = now.plus(CHECKPOINTER_REARM);
                previousCounters = null;
                lastAvgSyncMs = null;
                log.warn("db-probe: pg_stat_checkpointer unreadable, checkpoint signal off for 60 min");
            }
            return;
        }
        checkpointerUnreadableStreak = 0;
        CheckpointCounters current = counters.get();
        CheckpointCounters previous = previousCounters;
        previousCounters = current;
        if (previous == null || current.numDone() < previous.numDone()
                || current.syncTimeMs() < previous.syncTimeMs() || current.numDone() == previous.numDone()) {
            return;
        }
        long checkpoints = current.numDone() - previous.numDone();
        double avgSync = (current.syncTimeMs() - previous.syncTimeMs()) / checkpoints;
        lastAvgSyncMs = avgSync;
        if (avgSync > props.checkpointSyncAlertMs()
                && (lastCheckpointAlert == null || !now.isBefore(lastCheckpointAlert.plus(REALERT)))) {
            lastCheckpointAlert = now;
            String detail = "avg_sync_ms=" + Math.round(avgSync) + " checkpoints=" + checkpoints;
            ExternalCallFailure.of(SERVICE, "checkpoint").reason(REASON_SLOW_CHECKPOINT).detail(detail).log(log);
        }
    }

    private void recordSummary(ProbeSample sample, Instant now) {
        if (summaryStart == null) {
            summaryStart = now;
        }
        hourSamples.add(sample);
        if (isSlow(sample)) {
            hourSlow++;
        }
        if (now.isBefore(summaryStart.plus(SUMMARY_EVERY))) {
            return;
        }
        List<Long> totals = hourSamples.stream().map(ProbeSample::totalMs).sorted().toList();
        log.info("db-probe hourly samples={} p50_ms={} max_ms={} slow={} ckpt_avg_sync_ms={} db_mb={}", totals.size(),
                totals.get(totals.size() / 2), totals.get(totals.size() - 1), hourSlow,
                lastAvgSyncMs == null ? "n/a" : Math.round(lastAvgSyncMs),
                lastDbSizeMb == null ? "na" : lastDbSizeMb);
        hourSamples.clear();
        hourSlow = 0;
        summaryStart = now;
    }
}
