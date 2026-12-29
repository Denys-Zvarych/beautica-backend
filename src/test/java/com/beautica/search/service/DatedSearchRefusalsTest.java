package com.beautica.search.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("DatedSearchRefusals — the 503 of dated search in the log and in Sentry (phase 757 D16)")
class DatedSearchRefusalsTest {

    private static final Pattern UUID_SHAPE =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2027-03-01T08:00:00Z"));
    private final DatedSearchRefusals refusals = new DatedSearchRefusals(clock);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(DatedSearchRefusals.class);

    @BeforeEach
    void listen() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void stopListening() {
        logger.detachAppender(appender);
    }

    private List<String> lines(Level level) {
        return appender.list.stream()
                .filter(event -> event.getLevel() == level)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private void record(int times) {
        for (int i = 0; i < times; i++) {
            refusals.record(DatedSearchRefusals.Reason.WAIT_OVER);
        }
    }

    @Test
    void should_logOncePerMinuteWithTheNumberHeldBack_when_oneReasonRepeats() {
        record(3);
        clock.advance(Duration.ofSeconds(59));
        record(1);
        assertThat(lines(Level.WARN)).containsExactly("dated_search_refused reason=wait_over suppressed=0");

        clock.advance(Duration.ofSeconds(1));
        record(1);

        assertThat(lines(Level.WARN)).containsExactly(
                "dated_search_refused reason=wait_over suppressed=0",
                "dated_search_refused reason=wait_over suppressed=3");
    }

    @Test
    void should_keepReasonsApart_when_theyDiffer() {
        refusals.record(DatedSearchRefusals.Reason.NO_CONNECTION);
        refusals.record(DatedSearchRefusals.Reason.TIMEOUT);
        refusals.gateRefused(DatedSearchGate.Refusal.ACCOUNT_FULL);
        refusals.gateRefused(DatedSearchGate.Refusal.APP_FULL);
        refusals.gateRefused(DatedSearchGate.Refusal.INTERRUPTED);

        assertThat(lines(Level.WARN)).extracting(line -> line.split(" ")[1]).containsExactly(
                "reason=no_connection", "reason=timeout", "reason=account_full", "reason=app_full",
                "reason=interrupted");
    }

    @Test
    void should_raiseExactlyOneError_when_thirtyRefusalsArrive() {
        record(29);
        assertThat(lines(Level.ERROR)).isEmpty();

        record(1);
        record(40);

        assertThat(lines(Level.ERROR)).singleElement().asString()
                .contains("service=search", "op=dated", "reason=dated_busy");
        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(line -> UUID_SHAPE.matcher(line).find());
    }

    @Test
    void should_warnButNeverAlert_when_oneAccountIsFull() {
        record(29);
        for (int i = 0; i < 100; i++) {
            refusals.record(DatedSearchRefusals.Reason.ACCOUNT_FULL);
        }

        assertThat(lines(Level.ERROR)).isEmpty();
        assertThat(lines(Level.WARN)).anyMatch(line -> line.contains("reason=account_full"));
    }

    @Test
    void should_raiseOneError_when_threeWindowsInARowAreBusy() {
        for (int window = 0; window < 3; window++) {
            record(30);
            clock.advance(DatedSearchRefusals.ALERT_WINDOW);
        }

        assertThat(lines(Level.ERROR)).hasSize(1);
    }

    @Test
    void should_raiseAgainOnlyAfterTheCooldown_when_stillBusy() {
        record(30);

        clock.advance(Duration.ofMinutes(59));
        record(30);
        assertThat(lines(Level.ERROR)).hasSize(1);

        clock.advance(Duration.ofMinutes(1));
        record(1);

        assertThat(lines(Level.ERROR)).hasSize(2);
    }
}
