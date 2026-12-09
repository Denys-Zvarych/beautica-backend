package com.beautica.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.hibernate.exception.JDBCConnectionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import com.beautica.notification.mail.BrevoApiProperties;
import com.beautica.notification.mail.MailTransportConfig;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SchedulingConfig scheduled-task error handler — log level, throwable and message hygiene")
class SchedulingConfigTest {

    private static final String DETAIL = "Detail: Key (email)=(canary@x.ua) already exists.";

    private final Logger logger = (Logger) LoggerFactory.getLogger(SchedulingConfig.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final MutableClock clock = new MutableClock();
    private final SchedulingConfig.ScheduledTaskErrorHandler handler =
            new SchedulingConfig.ScheduledTaskErrorHandler(clock);

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-09T10:00:00Z");

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static Throwable connectionFailure() {
        return new CannotGetJdbcConnectionException("down", new SQLException("io", "08006"));
    }

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    @Test
    @DisplayName("scheduled-task error — ERROR with the throwable attached; message text never a log parameter")
    void should_logThrowableNotMessage_when_scheduledTaskFails() {
        handler.handleError(new DataIntegrityViolationException(DETAIL));

        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.get(0);
        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
        assertThat(event.getFormattedMessage())
                .isEqualTo("Scheduled task error [DataIntegrityViolationException]")
                .doesNotContain("canary@x.ua");
        assertThat(event.getThrowableProxy()).isNotNull();
        assertThat(event.getThrowableProxy().getClassName())
                .isEqualTo(DataIntegrityViolationException.class.getName());
    }

    @Test
    @DisplayName("transient DB failure (nested cause) — WARN, one line, no stack trace")
    void should_logWarnWithoutThrowable_when_transientDbFailure() {
        handler.handleError(new RuntimeException("wrap",
                new CannotGetJdbcConnectionException("down", new SQLException("s",
                        new ConnectException("refused")))));

        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.get(0);
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getThrowableProxy()).isNull();
        assertThat(event.getFormattedMessage()).contains("ConnectException");
    }

    @Test
    @DisplayName("Sentry chain CannotCreateTransaction <- JDBCConnection <- SQLTransientConnection <- SQLException(08006) <- SocketTimeout — one WARN, no throwable, root named")
    void should_logSingleWarn_when_sentryCannotCreateTransactionChain() {
        var socket = new SocketTimeoutException("Read timed out");
        var psql = new SQLException("io", "08006", socket);
        var hikari = new SQLTransientConnectionException("HikariPool-1 - Connection is not available", psql);
        var hibernate = new JDBCConnectionException("unable to obtain connection", hikari);

        handler.handleError(
                new CannotCreateTransactionException("Could not open JPA EntityManager", hibernate));

        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.get(0);
        assertThat(event.getLevel()).as("level, actual=%s", event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getThrowableProxy()).isNull();
        assertThat(event.getFormattedMessage()).contains("CannotCreateTransactionException").contains("root=SocketTimeoutException");
    }

    @Test
    @DisplayName("DataAccessResourceFailureException wrapping a Hikari timeout — one WARN, no throwable")
    void should_logSingleWarn_when_dataAccessResourceFailureWrapsHikariTimeout() {
        handler.handleError(new DataAccessResourceFailureException("Failed to obtain JDBC Connection",
                new SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 30000ms.")));

        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.get(0);
        assertThat(event.getLevel()).as("level, actual=%s", event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getThrowableProxy()).isNull();
        assertThat(event.getFormattedMessage()).contains("root=SQLTransientConnectionException");
    }

    @Test
    @DisplayName("non-transient SQLException chain (integrity violation) still logs ERROR with the throwable")
    void should_logError_when_nonTransientPsqlChain() {
        handler.handleError(new DataIntegrityViolationException("dup",
                new SQLException("duplicate key", "23505")));

        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getLevel()).isEqualTo(Level.ERROR);
        assertThat(appender.list.get(0).getThrowableProxy()).isNotNull();
    }

    @Test
    @DisplayName("QueryTimeoutException (statement timeout) is not a connection failure — ERROR with throwable")
    void should_logError_when_queryTimeout() {
        handler.handleError(new QueryTimeoutException("statement timeout"));

        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getLevel()).isEqualTo(Level.ERROR);
        assertThat(appender.list.get(0).getThrowableProxy()).isNotNull();
    }

    @Test
    @DisplayName("CannotAcquireLockException is not a connection failure — ERROR with throwable")
    void should_logError_when_cannotAcquireLock() {
        handler.handleError(new CannotAcquireLockException("deadlock"));

        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getLevel()).isEqualTo(Level.ERROR);
        assertThat(appender.list.get(0).getThrowableProxy()).isNotNull();
    }

    @Test
    @DisplayName("bare SocketTimeoutException (e.g. HTTP client) — ERROR with throwable")
    void should_logError_when_bareSocketTimeout() {
        handler.handleError(new SocketTimeoutException("Read timed out"));

        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getLevel()).isEqualTo(Level.ERROR);
        assertThat(appender.list.get(0).getThrowableProxy()).isNotNull();
    }

    @Test
    @DisplayName("connection failure streak older than 5 minutes escalates to ERROR with the throwable")
    void should_logErrorWithThrowable_when_connectionFailureStreakExceedsFiveMinutes() {
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(4));
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(2));

        handler.handleError(connectionFailure());

        assertThat(appender.list).extracting(ILoggingEvent::getLevel)
                .containsExactly(Level.WARN, Level.WARN, Level.ERROR);
        assertThat(appender.list.get(2).getThrowableProxy()).isNotNull();
    }

    @Test
    @DisplayName("a connection failure after a quiet gap over 5 minutes starts a new streak and logs WARN again")
    void should_logWarnAgain_when_connectionFailureFollowsQuietGap() {
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(4));
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(2));
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(6));

        handler.handleError(connectionFailure());

        assertThat(appender.list).extracting(ILoggingEvent::getLevel)
                .containsExactly(Level.WARN, Level.WARN, Level.ERROR, Level.WARN);
        assertThat(appender.list.get(3).getThrowableProxy()).isNull();
    }

    @Test
    @DisplayName("non-connection failures stay ERROR and do not start a connection-failure streak")
    void should_notStartStreak_when_nonConnectionFailure() {
        handler.handleError(new DataIntegrityViolationException("dup"));
        clock.now = clock.now.plus(Duration.ofMinutes(10));

        handler.handleError(connectionFailure());

        assertThat(appender.list).extracting(ILoggingEvent::getLevel).containsExactly(Level.ERROR, Level.WARN);
    }

    @Test
    @DisplayName("failures spanning exactly 5 minutes are still WARN; one second past flips to ERROR")
    void should_flipToError_when_streakSpanPassesFiveMinutesByOneSecond() {
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(2)).plusSeconds(30);
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(2)).plusSeconds(30);
        handler.handleError(connectionFailure());
        clock.now = clock.now.plusSeconds(1);

        handler.handleError(connectionFailure());

        assertThat(appender.list).extracting(ILoggingEvent::getLevel)
                .containsExactly(Level.WARN, Level.WARN, Level.WARN, Level.ERROR);
    }

    @Test
    @DisplayName("a quiet gap of exactly 5 minutes keeps the same streak (reset only when strictly longer)")
    void should_keepSameStreak_when_quietGapIsExactlyFiveMinutes() {
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(5));
        handler.handleError(connectionFailure());
        clock.now = clock.now.plusSeconds(1);

        handler.handleError(connectionFailure());

        assertThat(appender.list).extracting(ILoggingEvent::getLevel)
                .containsExactly(Level.WARN, Level.WARN, Level.ERROR);
    }

    @Test
    @DisplayName("a quiet gap one second over 5 minutes starts a new streak whose own window is measured from the new start")
    void should_startNewStreak_when_quietGapIsFiveMinutesAndOneSecond() {
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(5)).plusSeconds(1);
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(5));

        handler.handleError(connectionFailure());

        assertThat(appender.list).extracting(ILoggingEvent::getLevel)
                .containsExactly(Level.WARN, Level.WARN, Level.WARN);
    }

    @Test
    @DisplayName("a non-connection error in the middle of a streak logs ERROR and leaves the streak start intact")
    void should_keepStreakIntact_when_nonConnectionErrorInterruptsStreak() {
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(3));
        handler.handleError(connectionFailure());
        clock.now = clock.now.plus(Duration.ofMinutes(1));
        handler.handleError(new DataIntegrityViolationException("dup"));
        clock.now = clock.now.plus(Duration.ofMinutes(2));

        handler.handleError(connectionFailure());

        assertThat(appender.list).extracting(ILoggingEvent::getLevel)
                .containsExactly(Level.WARN, Level.WARN, Level.ERROR, Level.ERROR);
    }

    @Test
    @DisplayName("DataAccessResourceFailureException alone (e.g. disk full) is ERROR with the throwable")
    void should_logError_when_dataAccessResourceFailureWithoutConnectionCause() {
        handler.handleError(new DataAccessResourceFailureException("x", new SQLException("disk full", "53100")));

        assertThat(appender.list).singleElement().satisfies(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.ERROR);
            assertThat(e.getThrowableProxy()).isNotNull();
        });
    }

    @Test
    @DisplayName("scheduler shutdown grace exceeds the worst case of one outbox entry (Brevo API email + FCM push timeouts, read from the production yml)")
    void should_coverOneProdOutboxEntry_when_schedulerGraceCompared() {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(MailTransportConfig.class)
                .run(ctx -> {
                    var brevo = ctx.getBean(BrevoApiProperties.class);
                    var binder = Binder.get(ctx.getEnvironment());
                    Duration push = binder.bind("app.firebase.connect-timeout", Duration.class).get()
                            .plus(binder.bind("app.firebase.read-timeout", Duration.class).get());
                    long entryWorstCase = brevo.connectTimeout().plus(brevo.readTimeout()).plus(push).toSeconds();

                    assertThat(SchedulingConfig.SCHEDULER_SHUTDOWN_GRACE_SECONDS)
                            .as("a shorter grace cuts an in-flight outbox entry; it is re-sent on next boot (duplicate)")
                            .isGreaterThan((int) entryWorstCase)
                            .isEqualTo(30);
                });
    }
}
