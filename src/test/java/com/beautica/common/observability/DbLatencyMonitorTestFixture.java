package com.beautica.common.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.common.observability.DbLatencyProbe.ProbeSample;
import io.sentry.CheckIn;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.mockito.Mockito.mock;

/**
 * Shared base for the {@link DbLatencyMonitor} unit tests: sample constants, log-capture appender, minute helpers and
 * monitor construction (the probe runs inline via a direct executor).
 */
abstract class DbLatencyMonitorTestFixture {

    static final Instant T0 = Instant.parse("2026-12-16T10:00:00Z");
    static final ProbeSample FAST = new ProbeSample(1, 2, 3, false);
    static final ProbeSample SLOW = new ProbeSample(3, 12, 8108, false);
    static final ProbeSample FAILED = new ProbeSample(30000, 0, 0, true);

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(DbLatencyMonitor.class);
    protected final List<CheckIn> checkIns = new ArrayList<>();
    protected final DbLatencyProbe probe = mock(DbLatencyProbe.class);

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    static Instant at(int minute) {
        return T0.plusSeconds(60L * minute);
    }

    List<ILoggingEvent> at(Level level) {
        return appender.list.stream().filter(e -> e.getLevel() == level).toList();
    }

    static DbLatencyMonitorProperties props(int window, int trips, String slug) {
        return props(window, trips, slug, 5120);
    }

    static DbLatencyMonitorProperties props(int window, int trips, String slug, long volumeSizeMb) {
        return new DbLatencyMonitorProperties(true, 60000, 120000, 1000, window, trips, 5000, 10, slug, volumeSizeMb,
                70);
    }

    static DbLatencyMonitor monitor(DbLatencyProbe probe, Clock clock, long volumeSizeMb) {
        return new DbLatencyMonitor(props(5, 3, "", volumeSizeMb), probe, clock, c -> { }, Runnable::run);
    }

    static DbLatencyMonitor monitor(DbLatencyProbe probe, Clock clock, int window, int trips, String slug,
                                    Consumer<CheckIn> checkIns) {
        return new DbLatencyMonitor(props(window, trips, slug), probe, clock, checkIns, Runnable::run);
    }
}
