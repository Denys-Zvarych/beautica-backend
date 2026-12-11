package com.beautica.common.security;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReviewAccountRegistryTest {

    private final ReviewAccountSnapshotRepository repository = mock(ReviewAccountSnapshotRepository.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<Long> sleeps = new ArrayList<>();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger registryLogger = (Logger) LoggerFactory.getLogger(ReviewAccountRegistry.class);

    @AfterEach
    void detach() {
        registryLogger.detachAppender(appender);
        appender.stop();
    }

    private void captureLogs() {
        appender.start();
        registryLogger.addAppender(appender);
    }

    private ReviewAccountRegistry registry() {
        return new ReviewAccountRegistry(repository, meters, sleeps::add, Clock.systemUTC());
    }

    private static ReviewAccountRegistry.Snapshot snapshotWith(UUID masterId) {
        return new ReviewAccountRegistry.Snapshot(Set.of(), Set.of(masterId), Set.of(), Set.of(), Set.of());
    }

    @Test
    @DisplayName("a successful first load marks the registry loaded and exposes the review masters without sleeping")
    void should_loadSnapshotAndBecomeLoaded_when_firstLoadSucceeds() {
        UUID masterId = UUID.randomUUID();
        when(repository.load()).thenReturn(snapshotWith(masterId));
        ReviewAccountRegistry registry = registry();

        registry.afterSingletonsInstantiated();

        assertThat(registry.isLoaded()).isTrue();
        assertThat(registry.isReviewMaster(masterId)).isTrue();
        assertThat(sleeps).isEmpty();
    }

    @Test
    @DisplayName("a failing first load is retried after the initial backoff and the registry then becomes loaded")
    void should_retryWithBackoffAndRecover_when_firstLoadThrows() {
        UUID masterId = UUID.randomUUID();
        when(repository.load()).thenThrow(new IllegalStateException("db down")).thenReturn(snapshotWith(masterId));
        ReviewAccountRegistry registry = registry();
        assertThat(registry.isLoaded()).isFalse();

        registry.afterSingletonsInstantiated();

        assertThat(registry.isLoaded()).isTrue();
        assertThat(registry.isReviewMaster(masterId)).isTrue();
        assertThat(sleeps).containsExactly(250L);
        verify(repository, times(2)).load();
    }

    @Test
    @DisplayName("startup fails after the maximum number of attempts when every load fails")
    void should_failStartup_when_everyAttemptFails() {
        when(repository.load()).thenThrow(new IllegalStateException("db down"));
        ReviewAccountRegistry registry = registry();

        assertThatThrownBy(registry::afterSingletonsInstantiated).isInstanceOf(IllegalStateException.class);

        assertThat(registry.isLoaded()).isFalse();
        verify(repository, times(ReviewAccountRegistry.STARTUP_ATTEMPTS)).load();
    }

    @Test
    @DisplayName("a failing later refresh keeps the last good snapshot, logs ERROR with the throwable and counts the failure")
    void should_keepLastGoodSnapshot_when_laterRefreshFails() {
        UUID masterId = UUID.randomUUID();
        MutableClock clock = new MutableClock();
        when(repository.load()).thenReturn(snapshotWith(masterId)).thenThrow(new IllegalStateException("db down"));
        ReviewAccountRegistry registry = new ReviewAccountRegistry(repository, meters, sleeps::add, clock);
        registry.refresh();
        captureLogs();

        boolean ok = registry.refresh();

        assertThat(ok).isFalse();
        assertThat(registry.isLoaded()).isTrue();
        assertThat(registry.isReviewMaster(masterId)).isTrue();
        assertThat(failureCount()).isEqualTo(1.0);
        assertSingleErrorWithThrowable(IllegalStateException.class);
    }

    private static DataAccessResourceFailureException connectionDown() {
        return new DataAccessResourceFailureException("down", new SQLException("io", "08006"));
    }

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-09T10:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private double failureCount() {
        return meters.get("review_account_registry_refresh_failures_total").counter().count();
    }

    /** Registry with one good load at t0, then {@code failure} on the next refresh, run {@code secondsLater}. */
    private ReviewAccountRegistry refreshFailingAfter(RuntimeException failure, long secondsLater, UUID masterId) {
        MutableClock clock = new MutableClock();
        when(repository.load()).thenReturn(snapshotWith(masterId)).thenThrow(failure);
        ReviewAccountRegistry registry = new ReviewAccountRegistry(repository, meters, sleeps::add, clock);
        registry.refresh();
        clock.now = clock.now.plusSeconds(secondsLater);
        captureLogs();
        registry.refresh();
        return registry;
    }

    private void assertSingleErrorWithThrowable(Class<? extends RuntimeException> type) {
        assertThat(appender.list).singleElement().satisfies(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.ERROR);
            assertThat(e.getThrowableProxy()).isNotNull();
            assertThat(e.getThrowableProxy().getClassName()).isEqualTo(type.getName());
        });
    }

    @Test
    @DisplayName("connection failure within 5 minutes of last success: WARN, no throwable, snapshot kept, failure counted")
    void should_logWarnAndKeepSnapshot_when_connectionFailureWithinFiveMinutes() {
        UUID masterId = UUID.randomUUID();

        ReviewAccountRegistry registry = refreshFailingAfter(connectionDown(), 120, masterId);

        assertThat(registry.isReviewMaster(masterId)).isTrue();
        assertThat(failureCount()).isEqualTo(1.0);
        assertThat(appender.list).singleElement().satisfies(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.WARN);
            assertThat(e.getThrowableProxy()).isNull();
        });
    }

    @Test
    @DisplayName("connection failure exactly 300 s after last success: still WARN (boundary is inclusive)")
    void should_logWarn_when_connectionFailureAtExactlyFiveMinutes() {
        refreshFailingAfter(connectionDown(), 300, UUID.randomUUID());

        assertThat(appender.list).singleElement()
                .satisfies(e -> assertThat(e.getLevel()).isEqualTo(Level.WARN));
    }

    @Test
    @DisplayName("connection failure 301 s after last success: ERROR")
    void should_logError_when_connectionFailureAfterFiveMinutes() {
        UUID masterId = UUID.randomUUID();

        ReviewAccountRegistry registry = refreshFailingAfter(connectionDown(), 301, masterId);

        assertThat(registry.isReviewMaster(masterId)).isTrue();
        assertSingleErrorWithThrowable(DataAccessResourceFailureException.class);
    }

    @Test
    @DisplayName("non-connection failure (query timeout) within 5 minutes: ERROR")
    void should_logError_when_nonConnectionFailureWithinFiveMinutes() {
        refreshFailingAfter(new QueryTimeoutException("statement timeout"), 10, UUID.randomUUID());

        assertSingleErrorWithThrowable(QueryTimeoutException.class);
    }

    @Test
    @DisplayName("connection failure with no prior successful load: ERROR")
    void should_logError_when_connectionFailureAndNoPriorSuccess() {
        when(repository.load()).thenThrow(connectionDown());
        ReviewAccountRegistry registry = new ReviewAccountRegistry(repository, meters, sleeps::add, new MutableClock());
        captureLogs();

        registry.refresh();

        assertThat(failureCount()).isEqualTo(1.0);
        assertSingleErrorWithThrowable(DataAccessResourceFailureException.class);
    }
}
