package com.beautica.common.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.beautica.common.observability.DbLatencyProbe.CheckpointCounters;
import com.beautica.common.observability.DbLatencyProbe.ProbeSample;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DbLatencyMonitor — checkpoint cooldown, hourly summary, recovery severity, check-in status (REL-30)")
class DbLatencyMonitorSignalsTest extends DbLatencyMonitorTestFixture {

    private DbLatencyMonitor monitor(String slug, Clock clock) {
        return DbLatencyMonitorTestFixture.monitor(probe, clock, 5, 3, slug, checkIns::add);
    }

    private DbLatencyMonitor monitor() {
        return monitor("", Clock.systemUTC());
    }

    /** Checkpoint counters that advance by 2 checkpoints and 20 s of sync per minute (avg 10 s > 5 s threshold). */
    private static Optional<CheckpointCounters> slowCkpt(int minute) {
        return Optional.of(new CheckpointCounters(10L + 2L * minute, 1000.0 + 20000.0 * minute));
    }

    @Test
    @DisplayName("checkpoint alert is NOT re-emitted 59 minutes after the first one")
    void should_notReEmitCheckpoint_when_59MinutesAfterFirst() {
        DbLatencyMonitor m = monitor();
        for (int minute = 0; minute <= 60; minute++) {
            m.record(FAST, slowCkpt(minute), at(minute));
        }

        assertThat(at(Level.ERROR)).hasSize(1);
    }

    @Test
    @DisplayName("checkpoint alert re-emits exactly 60 minutes after the first one (D5 cooldown)")
    void should_reEmitCheckpoint_when_60MinutesAfterFirst() {
        DbLatencyMonitor m = monitor();
        for (int minute = 0; minute <= 61; minute++) {
            m.record(FAST, slowCkpt(minute), at(minute));
        }

        assertThat(at(Level.ERROR)).hasSize(2);
        assertThat(at(Level.ERROR).get(1).getMDCPropertyMap())
                .containsEntry(ExternalCallFailure.TAG_REASON, "slow_checkpoint_sync");
    }

    @Test
    @DisplayName("checkpoint cooldown is independent of the commit signal (both can alert in the same minute)")
    void should_alertBothSignals_when_commitAndCheckpointSlowTogether() {
        DbLatencyMonitor m = monitor();
        m.record(SLOW, slowCkpt(0), at(0));
        m.record(SLOW, slowCkpt(1), at(1));

        m.record(SLOW, slowCkpt(2), at(2));

        assertThat(at(Level.ERROR)).extracting(e -> e.getMDCPropertyMap().get(ExternalCallFailure.TAG_REASON))
                .containsExactlyInAnyOrder("slow_checkpoint_sync", "slow_commit");
    }

    @Test
    @DisplayName("recovered message is WARN (not ERROR) so Sentry creates no event for it")
    void should_logRecoveredAtWarnOnly_when_healthyStreakEnds() {
        DbLatencyMonitor m = monitor();
        for (int minute = 0; minute < 3; minute++) {
            m.record(SLOW, Optional.empty(), at(minute));
        }
        int errorsBefore = at(Level.ERROR).size();

        for (int minute = 3; minute < 13; minute++) {
            m.record(FAST, Optional.empty(), at(minute));
        }

        assertThat(at(Level.ERROR)).hasSize(errorsBefore);
        assertThat(at(Level.WARN)).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(msg -> msg.contains("recovered"))
                .containsExactly("db-probe recovered: 10 healthy samples in a row");
    }

    @Test
    @DisplayName("no recovery after 9 healthy samples (boundary below recovery-probes)")
    void should_stayDegraded_when_nineHealthySamples() {
        DbLatencyMonitor m = monitor();
        for (int minute = 0; minute < 3; minute++) {
            m.record(SLOW, Optional.empty(), at(minute));
        }

        for (int minute = 3; minute < 12; minute++) {
            m.record(FAST, Optional.empty(), at(minute));
        }

        assertThat(at(Level.WARN)).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(msg -> msg.contains("recovered"));
    }

    @Test
    @DisplayName("hourly INFO summary carries sample count, p50, max, slow count and checkpoint avg")
    void should_summariseHour_when_mixOfSamplesAndCheckpoint() {
        DbLatencyMonitor m = monitor();
        for (int minute = 0; minute <= 60; minute++) {
            ProbeSample s = minute == 5 || minute == 6 ? SLOW : minute == 30 ? FAILED : FAST;
            // baseline at minute 0, one delta at minute 1 (2 ckpts, 4000 ms => avg 2000), then flat counters
            CheckpointCounters c = minute == 0 ? new CheckpointCounters(10, 1000)
                    : new CheckpointCounters(12, 5000);
            m.record(s, Optional.of(c), at(minute));
        }

        assertThat(at(Level.INFO)).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("db-probe hourly samples=61 p50_ms=6 max_ms=30000 slow=3 ckpt_avg_sync_ms=2000 db_mb=na");
    }

    @Test
    @DisplayName("hourly p50 is the median, not the minimum, when most samples are slow")
    void should_reportMedian_when_majorityOfSamplesSlow() {
        DbLatencyMonitor m = monitor();
        for (int minute = 0; minute <= 60; minute++) {
            m.record(minute % 2 == 0 ? SLOW : FAST, Optional.empty(), at(minute));
        }

        assertThat(at(Level.INFO)).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("db-probe hourly samples=61 p50_ms=8123 max_ms=8123 slow=31 ckpt_avg_sync_ms=n/a db_mb=na");
    }

    @Test
    @DisplayName("summary shows n/a when no checkpoint delta was ever computed")
    void should_showNotAvailable_when_noCheckpointData() {
        DbLatencyMonitor m = monitor();
        for (int minute = 0; minute <= 60; minute++) {
            m.record(FAST, Optional.empty(), at(minute));
        }

        assertThat(at(Level.INFO).get(0).getFormattedMessage()).endsWith("ckpt_avg_sync_ms=n/a db_mb=na");
    }

    @Test
    @DisplayName("no summary at 59 minutes")
    void should_notSummarise_when_lessThanAnHour() {
        DbLatencyMonitor m = monitor();
        for (int minute = 0; minute <= 59; minute++) {
            m.record(FAST, Optional.empty(), at(minute));
        }

        assertThat(at(Level.INFO)).isEmpty();
    }

    @Test
    @DisplayName("second summary starts from a clean window (counts reset after emission)")
    void should_resetCounters_when_summaryEmitted() {
        DbLatencyMonitor m = monitor();
        for (int minute = 0; minute <= 120; minute++) {
            m.record(minute == 2 ? FAILED : FAST, Optional.empty(), at(minute));
        }

        assertThat(at(Level.INFO)).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("db-probe hourly samples=61 p50_ms=6 max_ms=30000 slow=1 ckpt_avg_sync_ms=n/a db_mb=na",
                        "db-probe hourly samples=60 p50_ms=6 max_ms=6 slow=0 ckpt_avg_sync_ms=n/a db_mb=na");
    }

    @Test
    @DisplayName("check-in turns ERROR while degraded and OK again after recovery")
    void should_sendErrorThenOkCheckIn_when_degradedThenRecovered() {
        when(probe.readCheckpointer()).thenReturn(Optional.empty());
        DbLatencyMonitor m = monitor("db-write-probe", Clock.fixed(T0, ZoneOffset.UTC));
        when(probe.writeProbe()).thenReturn(SLOW, SLOW, SLOW, FAST);

        for (int i = 0; i < 13; i++) {
            m.evaluate();
        }

        assertThat(checkIns).extracting(c -> c.getStatus()).hasSize(13)
                .startsWith("ok", "ok", "error").endsWith("error", "ok");
        assertThat(checkIns.get(11).getStatus()).isEqualTo("error");
    }

    @Test
    @DisplayName("re-degrading inside the 60 min cooldown logs one WARN, no ERROR, state degraded; ERROR again at +60")
    void should_warnOnceNotError_when_reDegradedWithinCooldown() {
        DbLatencyMonitor m = monitor();
        for (int minute = 0; minute <= 2; minute++) {
            m.record(SLOW, Optional.empty(), at(minute));
        }
        for (int minute = 3; minute <= 12; minute++) {
            m.record(FAST, Optional.empty(), at(minute));
        }
        for (int minute = 13; minute <= 15; minute++) {
            m.record(SLOW, Optional.empty(), at(minute));
        }

        assertThat(at(Level.ERROR)).hasSize(1);
        assertThat(at(Level.WARN)).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(msg -> msg.contains("degraded again")).hasSize(1);
        assertThat(m.isDegraded()).isTrue();

        for (int minute = 16; minute <= 62; minute++) {
            m.record(SLOW, Optional.empty(), at(minute));
        }

        assertThat(at(Level.ERROR)).hasSize(2);
    }

    @Test
    @DisplayName("a tick while the previous probe is still in flight submits nothing; the next tick after it runs")
    void should_skipTick_when_previousProbeInFlight() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(probe.writeProbe()).thenAnswer(inv -> {
            started.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return FAST;
        });
        when(probe.readCheckpointer()).thenReturn(Optional.empty());
        ExecutorService real = Executors.newSingleThreadExecutor();
        List<Future<?>> submitted = new CopyOnWriteArrayList<>();
        DbLatencyMonitor m = new DbLatencyMonitor(DbLatencyMonitorTestFixture.props(5, 3, ""), probe,
                Clock.systemUTC(), checkIns::add, r -> submitted.add(real.submit(r)));
        try {
            m.evaluate();
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

            m.evaluate();

            assertThat(submitted).hasSize(1);

            release.countDown();
            submitted.get(0).get(10, TimeUnit.SECONDS);
            m.evaluate();

            assertThat(submitted).hasSize(2);
            submitted.get(1).get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            real.shutdownNow();
        }
    }

    @Test
    @DisplayName("The checkpointer is not read again within the 60 min window after three unreadable reads")
    void should_skipCheckpointerRead_when_signalOff() {
        when(probe.writeProbe()).thenReturn(FAST);
        when(probe.readCheckpointer()).thenReturn(Optional.empty());
        DbLatencyMonitor m = monitor("", Clock.fixed(T0, ZoneOffset.UTC));

        for (int i = 0; i < 5; i++) {
            m.evaluate();
        }

        verify(probe, times(3)).readCheckpointer();
    }

    @Test
    @DisplayName("Signal 2 is not read at +59 min, re-arms at +60 min, the first good read only baselines and the next computes a delta")
    void should_rearmCheckpointer_when_sixtyMinutesPassed() {
        when(probe.writeProbe()).thenReturn(FAST);
        when(probe.readCheckpointer()).thenReturn(Optional.empty());
        MutableClock clock = new MutableClock(T0);
        DbLatencyMonitor m = monitor("", clock);
        for (int i = 0; i < 3; i++) {
            m.evaluate();
        }
        clock.set(at(59));

        m.evaluate();

        verify(probe, times(3)).readCheckpointer();

        when(probe.readCheckpointer()).thenReturn(Optional.of(new CheckpointCounters(10, 1000)),
                Optional.of(new CheckpointCounters(12, 61000)));
        clock.set(at(60));
        m.evaluate();

        verify(probe, times(4)).readCheckpointer();
        assertThat(at(Level.ERROR)).isEmpty();

        clock.set(at(61));
        m.evaluate();

        assertThat(at(Level.ERROR)).hasSize(1);
        assertThat(at(Level.WARN)).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("db-probe: pg_stat_checkpointer unreadable, checkpoint signal off for 60 min");
    }

    @Test
    @DisplayName("Summary shows n/a once the checkpoint signal trips off, not the stale last average")
    void should_showNaInSummary_when_checkpointSignalTrippedOff() {
        DbLatencyMonitor m = monitor();
        m.record(FAST, slowCkpt(0), at(0));
        m.record(FAST, slowCkpt(1), at(1));
        for (int minute = 2; minute <= 4; minute++) {
            m.record(FAST, Optional.empty(), at(minute));
        }

        for (int minute = 5; minute <= 60; minute++) {
            m.record(FAST, Optional.empty(), at(minute));
        }

        assertThat(at(Level.INFO).get(0).getFormattedMessage()).endsWith("ckpt_avg_sync_ms=n/a db_mb=na");
    }

    private static final long MB = 1_048_576L;
    private static final long VOLUME_MB = 1000;

    private DbLatencyMonitor sizeMonitor(Clock clock, long volumeMb) {
        when(probe.writeProbe()).thenReturn(FAST);
        return DbLatencyMonitorTestFixture.monitor(probe, clock, volumeMb);
    }

    private List<ILoggingEvent> sizeErrors() {
        return at(Level.ERROR).stream()
                .filter(e -> "db_size_high".equals(e.getMDCPropertyMap().get(ExternalCallFailure.TAG_REASON))).toList();
    }

    @Test
    @DisplayName("69 % of the volume raises no ERROR")
    void should_notAlert_when_dbSize69Percent() {
        DbLatencyMonitor m = sizeMonitor(Clock.systemUTC(), VOLUME_MB);

        m.recordDbSize(OptionalLong.of(699 * MB), at(0));

        assertThat(at(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("70 % raises exactly one db_size_high ERROR with a numbers-only detail")
    void should_alertOnce_when_dbSize70Percent() {
        DbLatencyMonitor m = sizeMonitor(Clock.systemUTC(), VOLUME_MB);

        m.recordDbSize(OptionalLong.of(700 * MB), at(0));

        assertThat(sizeErrors()).hasSize(1);
        ILoggingEvent event = sizeErrors().get(0);
        assertThat(event.getMDCPropertyMap()).containsEntry(ExternalCallFailure.TAG_SERVICE, "postgres");
        assertThat(event.getArgumentArray()[5].toString()).isEqualTo("db_mb=700 volume_mb=1000 pct=70");
    }

    @Test
    @DisplayName("two runs 23 h 59 min apart read the size once")
    void should_readOnce_when_runsLessThan24hApart() {
        MutableClock clock = new MutableClock(T0);
        DbLatencyMonitor m = sizeMonitor(clock, VOLUME_MB);
        when(probe.readDatabaseSizeBytes()).thenReturn(OptionalLong.of(10 * MB));
        m.evaluate();

        clock.set(T0.plusSeconds(24 * 3600 - 60));
        m.evaluate();

        verify(probe, times(1)).readDatabaseSizeBytes();
    }

    @Test
    @DisplayName("a run exactly 24 h after the previous read reads again")
    void should_readAgain_when_24hElapsed() {
        MutableClock clock = new MutableClock(T0);
        DbLatencyMonitor m = sizeMonitor(clock, VOLUME_MB);
        when(probe.readDatabaseSizeBytes()).thenReturn(OptionalLong.of(10 * MB));
        m.evaluate();

        clock.set(T0.plusSeconds(24 * 3600));
        m.evaluate();

        verify(probe, times(2)).readDatabaseSizeBytes();
    }

    @Test
    @DisplayName("volume-size-mb = 0 never calls the size read")
    void should_neverRead_when_volumeSizeZero() {
        DbLatencyMonitor m = sizeMonitor(Clock.systemUTC(), 0);

        m.evaluate();

        verify(probe, never()).readDatabaseSizeBytes();
    }

    @Test
    @DisplayName("an empty read raises no ERROR and the next read is 24 h later")
    void should_waitADay_when_readEmpty() {
        MutableClock clock = new MutableClock(T0);
        DbLatencyMonitor m = sizeMonitor(clock, VOLUME_MB);
        when(probe.readDatabaseSizeBytes()).thenReturn(OptionalLong.empty());
        m.evaluate();

        clock.set(T0.plusSeconds(3600));
        m.evaluate();
        clock.set(T0.plusSeconds(24 * 3600));
        m.evaluate();

        assertThat(sizeErrors()).isEmpty();
        verify(probe, times(2)).readDatabaseSizeBytes();
    }

    @Test
    @DisplayName("the hourly line ends with db_mb=<n> after a read")
    void should_appendDbMb_when_sizeRead() {
        DbLatencyMonitor m = sizeMonitor(Clock.systemUTC(), VOLUME_MB);
        m.recordDbSize(OptionalLong.of(123 * MB), at(0));

        for (int minute = 0; minute <= 60; minute++) {
            m.record(FAST, Optional.empty(), at(minute));
        }

        assertThat(at(Level.INFO).get(0).getFormattedMessage()).endsWith("ckpt_avg_sync_ms=n/a db_mb=123");
    }

    @Test
    @DisplayName("the size alert leaves the commit and checkpoint cooldowns untouched")
    void should_keepOtherSignalsIndependent_when_sizeAlerts() {
        DbLatencyMonitor m = sizeMonitor(Clock.systemUTC(), VOLUME_MB);
        m.recordDbSize(OptionalLong.of(900 * MB), at(0));

        m.record(SLOW, slowCkpt(0), at(0));
        m.record(SLOW, slowCkpt(1), at(1));
        m.record(SLOW, slowCkpt(2), at(2));

        assertThat(at(Level.ERROR)).extracting(e -> e.getMDCPropertyMap().get(ExternalCallFailure.TAG_REASON))
                .containsExactlyInAnyOrder("db_size_high", "slow_checkpoint_sync", "slow_commit");
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void set(Instant instant) {
            this.now = instant;
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
