package com.beautica.common.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.beautica.common.observability.DbLatencyProbe.CheckpointCounters;
import com.beautica.common.observability.DbLatencyProbe.ProbeSample;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@DisplayName("DbLatencyMonitor — slow-commit window, checkpoint sync, recovery, hourly summary (REL-30)")
class DbLatencyMonitorTest extends DbLatencyMonitorTestFixture {

    private static final String DETAIL_REGEX = "^[a-z_]+=[0-9/]+( [a-z_]+=[0-9/]+)*$";

    private DbLatencyMonitor monitor(int window, int trips) {
        return DbLatencyMonitorTestFixture.monitor(probe, Clock.systemUTC(), window, trips, "", checkIns::add);
    }

    private static Optional<CheckpointCounters> none() {
        return Optional.empty();
    }

    private void feed(DbLatencyMonitor m, int from, ProbeSample... samples) {
        for (int i = 0; i < samples.length; i++) {
            m.record(samples[i], Optional.empty(), at(from + i));
        }
    }

    @Test
    @DisplayName("Two slow samples out of five raise no alert")
    void should_notAlert_when_twoOfFiveSlow() {
        DbLatencyMonitor m = monitor(5, 3);

        feed(m, 0, SLOW, FAST, SLOW, FAST, FAST);

        assertThat(at(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("Three slow samples out of five raise exactly one ERROR")
    void should_alertOnce_when_threeOfFiveSlow() {
        DbLatencyMonitor m = monitor(5, 3);

        feed(m, 0, SLOW, FAST, SLOW, FAST, SLOW);

        assertThat(at(Level.ERROR)).hasSize(1);
    }

    @Test
    @DisplayName("A trips value above the window size can never raise an alert")
    void should_notAlert_when_tripsExceedWindow() {
        // falsification: trips = window + 1 can never be reached by 3 slow samples
        DbLatencyMonitor m = monitor(5, 6);

        feed(m, 0, SLOW, FAST, SLOW, FAST, SLOW);

        assertThat(at(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("A still-slow database does not re-emit the ERROR 59 minutes after the first one")
    void should_notReEmit_when_59MinutesAfterFirstAlert() {
        DbLatencyMonitor m = monitor(5, 3);
        feed(m, 0, SLOW, SLOW, SLOW);
        int firstAlert = 2;

        for (int minute = firstAlert + 1; minute <= firstAlert + 59; minute++) {
            m.record(SLOW, none(), at(minute));
        }

        assertThat(at(Level.ERROR)).hasSize(1);
    }

    @Test
    @DisplayName("A still-slow database re-emits the ERROR exactly once 60 minutes after the first one")
    void should_reEmitOnce_when_60MinutesAfterFirstAlert() {
        DbLatencyMonitor m = monitor(5, 3);
        feed(m, 0, SLOW, SLOW, SLOW);
        int firstAlert = 2;
        for (int minute = firstAlert + 1; minute <= firstAlert + 59; minute++) {
            m.record(SLOW, none(), at(minute));
        }

        m.record(SLOW, none(), at(firstAlert + 60));

        assertThat(at(Level.ERROR)).hasSize(2);
    }

    @Test
    @DisplayName("Ten healthy samples in a row log a recovered WARN and re-arm the alert")
    void should_warnRecoveredAndRearm_when_tenHealthySamples() {
        DbLatencyMonitor m = monitor(5, 3);
        feed(m, 0, SLOW, SLOW, SLOW);

        for (int minute = 3; minute < 13; minute++) {
            m.record(FAST, none(), at(minute));
        }
        feed(m, 70, SLOW, SLOW, SLOW);

        assertThat(at(Level.WARN)).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(msg -> msg.contains("recovered"));
        assertThat(at(Level.ERROR)).hasSize(2);
    }

    @Test
    @DisplayName("Three failed probes count as slow and raise one ERROR with reason probe_failed")
    void should_countFailedProbeAsSlow_when_probeThrows() {
        DbLatencyMonitor m = monitor(5, 3);

        feed(m, 0, FAILED, FAILED, FAILED);

        assertThat(at(Level.ERROR)).hasSize(1);
        assertThat(at(Level.ERROR).get(0).getMDCPropertyMap())
                .containsEntry(ExternalCallFailure.TAG_REASON, "probe_failed");
    }

    @Test
    @DisplayName("A commit alert carries service postgres, reason slow_commit and a numbers-only detail")
    void should_logPostgresServiceReasonAndNumbersOnlyDetail_when_commitAlert() {
        DbLatencyMonitor m = monitor(5, 3);

        feed(m, 0, SLOW, SLOW, SLOW);

        ILoggingEvent event = at(Level.ERROR).get(0);
        assertThat(event.getMDCPropertyMap()).containsEntry(ExternalCallFailure.TAG_SERVICE, "postgres")
                .containsEntry(ExternalCallFailure.TAG_REASON, "slow_commit");
        assertThat(event.getArgumentArray()[5].toString()).matches(DETAIL_REGEX);
    }

    @Test
    @DisplayName("An average checkpoint sync time above the threshold raises one slow_checkpoint_sync ERROR")
    void should_alertCheckpoint_when_avgSyncAboveThreshold() {
        DbLatencyMonitor m = monitor(5, 3);
        m.record(FAST, Optional.of(new CheckpointCounters(10, 1000)), at(0));

        m.record(FAST, Optional.of(new CheckpointCounters(12, 61000)), at(1));

        ILoggingEvent event = at(Level.ERROR).get(0);
        assertThat(event.getMDCPropertyMap()).containsEntry(ExternalCallFailure.TAG_SERVICE, "postgres")
                .containsEntry(ExternalCallFailure.TAG_REASON, "slow_checkpoint_sync");
        assertThat(event.getArgumentArray()[5].toString()).matches(DETAIL_REGEX);
    }

    @Test
    @DisplayName("An average checkpoint sync time below the threshold raises no alert")
    void should_notAlertCheckpoint_when_avgSyncBelowThreshold() {
        DbLatencyMonitor m = monitor(5, 3);
        m.record(FAST, Optional.of(new CheckpointCounters(10, 1000)), at(0));

        m.record(FAST, Optional.of(new CheckpointCounters(12, 1400)), at(1));

        assertThat(at(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("A checkpoint counter that goes down only re-baselines and raises no alert")
    void should_rebaselineWithoutAlert_when_counterDecreases() {
        DbLatencyMonitor m = monitor(5, 3);
        m.record(FAST, Optional.of(new CheckpointCounters(100, 900000)), at(0));

        m.record(FAST, Optional.of(new CheckpointCounters(2, 50000)), at(1));
        m.record(FAST, Optional.of(new CheckpointCounters(3, 50100)), at(2));

        assertThat(at(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("Two unreadable checkpointer reads in a row keep the checkpoint signal on")
    void should_keepSignalOn_when_twoConsecutiveUnreadable() {
        DbLatencyMonitor m = monitor(5, 3);

        m.record(FAST, Optional.empty(), at(0));
        m.record(FAST, Optional.empty(), at(1));
        m.record(FAST, Optional.of(new CheckpointCounters(10, 1000)), at(2));
        m.record(FAST, Optional.of(new CheckpointCounters(12, 61000)), at(3));

        assertThat(at(Level.WARN)).isEmpty();
        assertThat(at(Level.ERROR)).hasSize(1);
    }

    @Test
    @DisplayName("Three unreadable checkpointer reads in a row log one WARN and switch the signal off")
    void should_warnOnceAndStopSignal_when_threeConsecutiveUnreadable() {
        DbLatencyMonitor m = monitor(5, 3);

        m.record(FAST, Optional.empty(), at(0));
        m.record(FAST, Optional.empty(), at(1));
        m.record(FAST, Optional.empty(), at(2));
        m.record(FAST, Optional.empty(), at(3));
        m.record(FAST, Optional.of(new CheckpointCounters(10, 1000)), at(4));
        m.record(FAST, Optional.of(new CheckpointCounters(12, 61000)), at(5));

        assertThat(at(Level.WARN)).hasSize(1);
        assertThat(at(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("A single unreadable read between two good reads still yields a delta across the gap")
    void should_computeDeltaAcrossGap_when_unreadableBetweenTwoGoodReads() {
        DbLatencyMonitor m = monitor(5, 3);
        m.record(FAST, Optional.of(new CheckpointCounters(10, 1000)), at(0));
        m.record(FAST, Optional.empty(), at(1));

        m.record(FAST, Optional.of(new CheckpointCounters(12, 61000)), at(2));

        assertThat(at(Level.ERROR)).hasSize(1);
        assertThat(at(Level.ERROR).get(0).getMDCPropertyMap())
                .containsEntry(ExternalCallFailure.TAG_REASON, "slow_checkpoint_sync");
    }

    @Test
    @DisplayName("A good read after unreadable ones resets the unreadable streak")
    void should_resetStreak_when_goodReadFollowsMisses() {
        DbLatencyMonitor m = monitor(5, 3);

        m.record(FAST, Optional.empty(), at(0));
        m.record(FAST, Optional.empty(), at(1));
        m.record(FAST, Optional.of(new CheckpointCounters(10, 1000)), at(2));
        m.record(FAST, Optional.empty(), at(3));
        m.record(FAST, Optional.empty(), at(4));
        m.record(FAST, Optional.of(new CheckpointCounters(12, 61000)), at(5));

        assertThat(at(Level.WARN)).isEmpty();
        assertThat(at(Level.ERROR)).hasSize(1);
    }

    @Test
    @DisplayName("A sync time that goes down only re-baselines and the next delta alerts normally")
    void should_rebaselineWithoutAlert_when_syncTimeDecreases() {
        DbLatencyMonitor m = monitor(5, 3);
        m.record(FAST, Optional.of(new CheckpointCounters(10, 5000)), at(0));

        m.record(FAST, Optional.of(new CheckpointCounters(12, 100)), at(1));
        m.record(FAST, Optional.of(new CheckpointCounters(14, 4100)), at(2));

        assertThat(at(Level.ERROR)).isEmpty();

        m.record(FAST, Optional.of(new CheckpointCounters(16, 24100)), at(3));

        assertThat(at(Level.ERROR)).hasSize(1);
    }

    @Test
    @DisplayName("Fast failures mixed with healthy samples report probe_failed with the failure count")
    void should_reportProbeFailed_when_windowHoldsFastFailuresAndHealthySamples() {
        DbLatencyMonitor m = monitor(5, 3);
        ProbeSample healthy50 = new ProbeSample(5, 40, 5, false);
        ProbeSample fastFail = new ProbeSample(2, 0, 0, true);

        feed(m, 0, healthy50, healthy50, fastFail, fastFail, fastFail);

        assertThat(at(Level.ERROR)).hasSize(1);
        assertThat(at(Level.ERROR).get(0).getMDCPropertyMap())
                .containsEntry(ExternalCallFailure.TAG_REASON, "probe_failed");
        assertThat(at(Level.ERROR).get(0).getArgumentArray()[5].toString()).contains("failed=3 p_max_ms=50");
    }

    @Test
    @DisplayName("One hour of samples produces exactly one hourly INFO summary")
    void should_logHourlySummary_when_anHourPassed() {
        DbLatencyMonitor m = monitor(5, 3);

        for (int minute = 0; minute <= 60; minute++) {
            m.record(FAST, none(), at(minute));
        }

        assertThat(at(Level.INFO)).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("db-probe hourly samples=61 p50_ms=6 max_ms=6 slow=0 ckpt_avg_sync_ms=n/a db_mb=na");
    }

    @Test
    @DisplayName("A blank cron slug sends no Sentry check-in")
    void should_sendNothing_when_cronSlugBlank() {
        when(probe.writeProbe()).thenReturn(FAST);
        when(probe.readCheckpointer()).thenReturn(Optional.empty());
        DbLatencyMonitor m = DbLatencyMonitorTestFixture.monitor(probe, Clock.fixed(T0, ZoneOffset.UTC), 5, 3,
                "  ", checkIns::add);

        m.evaluate();

        assertThat(checkIns).isEmpty();
    }

    @Test
    @DisplayName("A configured cron slug and a healthy probe send one OK check-in")
    void should_sendOkCheckIn_when_slugSetAndHealthy() {
        when(probe.writeProbe()).thenReturn(FAST);
        when(probe.readCheckpointer()).thenReturn(Optional.empty());
        DbLatencyMonitor m = DbLatencyMonitorTestFixture.monitor(probe, Clock.fixed(T0, ZoneOffset.UTC), 5, 3,
                "db-write-probe", checkIns::add);

        m.evaluate();

        assertThat(checkIns).hasSize(1);
        assertThat(checkIns.get(0).getMonitorSlug()).isEqualTo("db-write-probe");
    }

    @Test
    @DisplayName("A throwing probe logs one WARN with the class name only, clears in-flight and the next tick runs")
    void should_warnAndRunNextTick_when_probeThrows() {
        when(probe.writeProbe()).thenThrow(new IllegalStateException("secret-detail")).thenReturn(FAST);
        when(probe.readCheckpointer()).thenReturn(Optional.empty());
        DbLatencyMonitor m = DbLatencyMonitorTestFixture.monitor(probe, Clock.fixed(T0, ZoneOffset.UTC), 5, 3,
                "db-write-probe", checkIns::add);

        m.evaluate();
        m.evaluate();

        assertThat(at(Level.WARN)).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("db-probe run failed: IllegalStateException");
        assertThat(checkIns).hasSize(1);
    }

    @Test
    @DisplayName("A rejected submit clears in-flight so the next tick can run")
    void should_clearInFlight_when_executorRejects() {
        when(probe.writeProbe()).thenReturn(FAST);
        when(probe.readCheckpointer()).thenReturn(Optional.empty());
        AtomicBoolean reject = new AtomicBoolean(true);
        DbLatencyMonitor m = new DbLatencyMonitor(DbLatencyMonitorTestFixture.props(5, 3, "db-write-probe"), probe,
                Clock.fixed(T0, ZoneOffset.UTC), checkIns::add, r -> {
            if (reject.get()) {
                throw new RejectedExecutionException();
            }
            r.run();
        });

        m.evaluate();
        assertThat(at(Level.WARN)).isEmpty();
        reject.set(false);
        m.evaluate();

        assertThat(checkIns).hasSize(1);
    }
}
