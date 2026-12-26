package com.beautica.common.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DbLatencyMonitor — phase 670 daily DB size alert: boundary, cadence, failure and hourly line (REL-33)")
class DbLatencyMonitorSizeAlertTest extends DbLatencyMonitorTestFixture {

    private static final long MB = 1_048_576L;
    private static final long VOLUME_MB = 1000;
    private static final long DAY_SECONDS = 24 * 3600;

    private DbLatencyMonitor sizeMonitor(Clock clock, long volumeMb) {
        when(probe.writeProbe()).thenReturn(FAST);
        return DbLatencyMonitorTestFixture.monitor(probe, clock, volumeMb);
    }

    private List<ILoggingEvent> sizeErrors() {
        return at(Level.ERROR).stream()
                .filter(e -> "db_size_high".equals(e.getMDCPropertyMap().get(ExternalCallFailure.TAG_REASON))).toList();
    }

    private void runHour(DbLatencyMonitor m) {
        for (int minute = 0; minute <= 60; minute++) {
            m.record(FAST, Optional.empty(), at(minute));
        }
    }

    @Test
    @DisplayName("one byte under 70 % of the volume raises no ERROR (exact threshold, not rounded up)")
    void should_notAlert_when_oneByteUnderThreshold() {
        DbLatencyMonitor m = sizeMonitor(Clock.systemUTC(), VOLUME_MB);

        m.recordDbSize(OptionalLong.of(700 * MB - 1), at(0));

        assertThat(sizeErrors()).isEmpty();
    }

    @Test
    @DisplayName("alert is ERROR with service tag postgres, reason db_size_high and numbers-only detail above the threshold")
    void should_tagErrorWithServiceAndReason_when_overThreshold() {
        DbLatencyMonitor m = sizeMonitor(Clock.systemUTC(), VOLUME_MB);

        m.recordDbSize(OptionalLong.of(950 * MB), at(0));

        assertThat(sizeErrors()).hasSize(1);
        ILoggingEvent event = sizeErrors().get(0);
        assertThat(event.getMDCPropertyMap()).containsEntry(ExternalCallFailure.TAG_SERVICE, "postgres")
                .containsEntry(ExternalCallFailure.TAG_REASON, "db_size_high");
        assertThat(event.getArgumentArray()[5].toString()).isEqualTo("db_mb=950 volume_mb=1000 pct=95")
                .matches("[a-z_]+=\\d+( [a-z_]+=\\d+)*");
    }

    @Test
    @DisplayName("the first probe run after boot reads the size immediately")
    void should_readSize_when_firstProbeAfterBoot() {
        DbLatencyMonitor m = sizeMonitor(Clock.fixed(T0, ZoneOffset.UTC), VOLUME_MB);
        when(probe.readDatabaseSizeBytes()).thenReturn(OptionalLong.of(10 * MB));

        m.evaluate();

        verify(probe, times(1)).readDatabaseSizeBytes();
    }

    @Test
    @DisplayName("while still above the threshold the alert repeats once per 24 h check, not before")
    void should_alertAgainOnlyAfter24h_when_stillAboveThreshold() {
        Clock[] now = {Clock.fixed(T0, ZoneOffset.UTC)};
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now[0].instant(); }
        };
        DbLatencyMonitor m = sizeMonitor(clock, VOLUME_MB);
        when(probe.readDatabaseSizeBytes()).thenReturn(OptionalLong.of(800 * MB));
        m.evaluate();

        now[0] = Clock.fixed(T0.plusSeconds(DAY_SECONDS - 60), ZoneOffset.UTC);
        m.evaluate();
        assertThat(sizeErrors()).hasSize(1);

        now[0] = Clock.fixed(T0.plusSeconds(DAY_SECONDS), ZoneOffset.UTC);
        m.evaluate();
        assertThat(sizeErrors()).hasSize(2);
    }

    @Test
    @DisplayName("volume-size-mb = 0 never alerts and never reads, even with a huge size passed to the seam")
    void should_neitherReadNorAlert_when_volumeSizeZero() {
        DbLatencyMonitor m = sizeMonitor(Clock.fixed(T0, ZoneOffset.UTC), 0);
        m.evaluate();
        m.recordDbSize(OptionalLong.of(900 * MB), at(0));

        runHour(m);

        verify(probe, never()).readDatabaseSizeBytes();
        assertThat(sizeErrors()).isEmpty();
        assertThat(at(Level.INFO).get(0).getFormattedMessage()).endsWith("db_mb=na");
    }

    @Test
    @DisplayName("a failed read leaves the hourly line at db_mb=na")
    void should_showNa_when_readFailedBeforeAnySuccess() {
        DbLatencyMonitor m = sizeMonitor(Clock.systemUTC(), VOLUME_MB);
        m.recordDbSize(OptionalLong.empty(), at(0));

        runHour(m);

        assertThat(at(Level.INFO).get(0).getFormattedMessage()).endsWith("db_mb=na");
        assertThat(sizeErrors()).isEmpty();
    }

    @Test
    @DisplayName("a failed read after a good one keeps the last known db_mb on the hourly line")
    void should_keepLastValue_when_laterReadFails() {
        DbLatencyMonitor m = sizeMonitor(Clock.systemUTC(), VOLUME_MB);
        m.recordDbSize(OptionalLong.of(123 * MB), at(0));
        m.recordDbSize(OptionalLong.empty(), at(1));

        runHour(m);

        assertThat(at(Level.INFO).get(0).getFormattedMessage()).endsWith("db_mb=123");
    }

    @Test
    @DisplayName("a newer read replaces db_mb on the hourly line")
    void should_showLatestValue_when_readRepeated() {
        DbLatencyMonitor m = sizeMonitor(Clock.systemUTC(), VOLUME_MB);
        m.recordDbSize(OptionalLong.of(100 * MB), at(0));
        m.recordDbSize(OptionalLong.of(250 * MB), at(1));

        runHour(m);

        assertThat(at(Level.INFO).get(0).getFormattedMessage()).endsWith("db_mb=250");
    }

    @Test
    @DisplayName("a read below the threshold writes no ERROR and no WARN of its own")
    void should_stayQuiet_when_belowThreshold() {
        DbLatencyMonitor m = sizeMonitor(Clock.systemUTC(), VOLUME_MB);

        m.recordDbSize(OptionalLong.of(10 * MB), at(0));

        assertThat(at(Level.ERROR)).isEmpty();
        assertThat(at(Level.WARN)).isEmpty();
    }
}
