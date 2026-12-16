package com.beautica.notification.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.notification.repository.NotificationOutboxRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("OutboxBacklogMonitor — unit")
class OutboxBacklogMonitorTest {

    private static final Instant NOW = Instant.parse("2026-12-16T10:00:00Z");

    private final NotificationOutboxRepository repository = mock(NotificationOutboxRepository.class);
    private final PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
    private final OutboxBacklogState state = new OutboxBacklogState();
    private final Logger monitorLogger = (Logger) LoggerFactory.getLogger(OutboxBacklogMonitor.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private OutboxBacklogMonitor monitor;

    @BeforeEach
    void setUp() {
        when(txManager.getTransaction(org.mockito.ArgumentMatchers.any())).thenReturn(new SimpleTransactionStatus());
        OutboxBacklogMonitorProperties props = new OutboxBacklogMonitorProperties(true, 60_000, 0, 15, 5);
        monitor = new OutboxBacklogMonitor(props, repository, txManager, Clock.fixed(NOW, ZoneOffset.UTC), state);
        appender.start();
        monitorLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        monitorLogger.detachAppender(appender);
    }

    private List<ILoggingEvent> events(Level level) {
        return appender.list.stream().filter(e -> e.getLevel() == level).toList();
    }

    private static Optional<Instant> waitingSince(Instant now, Duration age) {
        return Optional.of(now.minus(age));
    }

    @Test
    @DisplayName("no rows: OK and the snapshot is written")
    void should_writeOkSnapshot_when_noRows() {
        monitor.record(Optional.empty(), NOW);

        assertThat(state.get().stuck()).isFalse();
        assertThat(state.get().oldestAge()).isNull();
        assertThat(state.get().checkedAt()).isEqualTo(NOW);
        assertThat(events(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("oldest 14 min 59 s: OK")
    void should_stayOk_when_oldestJustBelowThreshold() {
        monitor.record(waitingSince(NOW, Duration.ofSeconds(14 * 60 + 59)), NOW);

        assertThat(state.get().stuck()).isFalse();
        assertThat(events(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("oldest exactly 15 min: STUCK with exactly one backlog_stuck ERROR")
    void should_alertOnce_when_oldestReachesThreshold() {
        monitor.record(waitingSince(NOW, Duration.ofMinutes(15)), NOW);

        assertThat(state.get().stuck()).isTrue();
        assertThat(events(Level.ERROR)).singleElement().satisfies(e -> {
            assertThat(e.getMDCPropertyMap()).containsEntry("ext_call_service", "outbox")
                    .containsEntry("ext_call_reason", "backlog_stuck");
            assertThat(e.getFormattedMessage()).contains("oldest_age_s=900", "stuck_after_s=900");
        });
    }

    @Test
    @DisplayName("still stuck: no re-alert at +59 min, one at +60 min")
    void should_realertOnlyAfterCooldown_when_stillStuck() {
        monitor.record(waitingSince(NOW, Duration.ofMinutes(20)), NOW);
        Instant t59 = NOW.plus(Duration.ofMinutes(59));
        monitor.record(waitingSince(t59, Duration.ofMinutes(80)), t59);
        assertThat(events(Level.ERROR)).hasSize(1);

        Instant t60 = NOW.plus(Duration.ofMinutes(60));
        monitor.record(waitingSince(t60, Duration.ofMinutes(81)), t60);

        assertThat(events(Level.ERROR)).hasSize(2);
    }

    @Test
    @DisplayName("recovery logs exactly one WARN")
    void should_warnOnce_when_recovered() {
        monitor.record(waitingSince(NOW, Duration.ofMinutes(20)), NOW);
        Instant later = NOW.plusSeconds(60);

        monitor.record(Optional.empty(), later);

        assertThat(events(Level.WARN)).singleElement()
                .satisfies(e -> assertThat(e.getFormattedMessage()).contains("outbox backlog recovered"));
        assertThat(state.get().stuck()).isFalse();
    }

    @Test
    @DisplayName("re-stuck within the cooldown: no ERROR, but stuck == true")
    void should_notAlertAgain_when_reStuckWithinCooldown() {
        monitor.record(waitingSince(NOW, Duration.ofMinutes(20)), NOW);
        Instant t1 = NOW.plusSeconds(60);
        monitor.record(Optional.empty(), t1);
        Instant t2 = NOW.plusSeconds(120);

        monitor.record(waitingSince(t2, Duration.ofMinutes(16)), t2);

        assertThat(events(Level.ERROR)).hasSize(1);
        assertThat(state.get().stuck()).isTrue();
    }

    @Test
    @DisplayName("repository failure: WARN with class name only, snapshot unchanged")
    void should_warnAndKeepSnapshot_when_repositoryThrows() {
        monitor.record(Optional.empty(), NOW.minusSeconds(60));
        OutboxBacklogState.Snapshot before = state.get();
        when(repository.findOldestEligiblePendingAt())
                .thenThrow(new DataAccessResourceFailureException("jdbc:postgresql://host secret-password"));

        monitor.check();

        assertThat(state.get()).isSameAs(before);
        assertThat(events(Level.WARN)).singleElement().satisfies(e -> {
            assertThat(e.getFormattedMessage()).contains("DataAccessResourceFailureException");
            assertThat(e.getFormattedMessage()).doesNotContain("secret-password");
        });
    }

    @Test
    @DisplayName("check(): a null transaction result is treated as an empty outbox (OK snapshot, no alert)")
    void should_writeOkSnapshot_when_transactionReturnsNull() {
        when(repository.findOldestEligiblePendingAt()).thenReturn(null);

        monitor.check();

        assertThat(state.get().stuck()).isFalse();
        assertThat(state.get().oldestAge()).isNull();
        assertThat(state.get().checkedAt()).isEqualTo(NOW);
        assertThat(events(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("check() reads the repository inside a transaction and records the result")
    void should_recordSnapshot_when_checkRuns() {
        when(repository.findOldestEligiblePendingAt()).thenReturn(Optional.of(NOW.minus(Duration.ofMinutes(16))));

        monitor.check();

        assertThat(state.get().stuck()).isTrue();
    }

    @Test
    @DisplayName("ERROR detail matches ^[a-z_]+=[0-9]+( [a-z_]+=[0-9]+)*$")
    void should_formatDetailAsKeyValueNumbers_when_alerting() {
        monitor.record(waitingSince(NOW, Duration.ofMinutes(33)), NOW);

        String message = events(Level.ERROR).get(0).getFormattedMessage();
        String detail = message.substring(message.indexOf("detail=") + "detail=".length());
        assertThat(detail).matches("^[a-z_]+=[0-9]+( [a-z_]+=[0-9]+)*$");
    }

    @Test
    @DisplayName("re-stuck after recovery once 60 min passed since the last alert: alerts again")
    void should_alertAgain_when_reStuckAfterCooldownElapsedAcrossRecovery() {
        monitor.record(waitingSince(NOW, Duration.ofMinutes(20)), NOW);
        Instant recovered = NOW.plus(Duration.ofMinutes(30));
        monitor.record(Optional.empty(), recovered);
        Instant reStuck = NOW.plus(Duration.ofMinutes(60));

        monitor.record(waitingSince(reStuck, Duration.ofMinutes(16)), reStuck);

        assertThat(events(Level.ERROR)).hasSize(2);
        assertThat(state.get().stuck()).isTrue();
    }

    @Test
    @DisplayName("re-stuck one second before the cooldown elapses (across recovery): no ERROR")
    void should_notAlert_when_reStuckJustBeforeCooldownAcrossRecovery() {
        monitor.record(waitingSince(NOW, Duration.ofMinutes(20)), NOW);
        monitor.record(Optional.empty(), NOW.plus(Duration.ofMinutes(30)));
        Instant reStuck = NOW.plus(Duration.ofMinutes(60)).minusSeconds(1);

        monitor.record(waitingSince(reStuck, Duration.ofMinutes(16)), reStuck);

        assertThat(events(Level.ERROR)).hasSize(1);
    }

    @Test
    @DisplayName("stuck ERROR never carries the repository timestamp or any non-numeric value")
    void should_notLeakAnythingButNumbers_when_alerting() {
        monitor.record(waitingSince(NOW, Duration.ofMinutes(20)), NOW);

        assertThat(events(Level.ERROR).get(0).getFormattedMessage()).doesNotContain("2026-12-16");
    }
}
