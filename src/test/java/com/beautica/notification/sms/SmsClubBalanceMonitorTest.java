package com.beautica.notification.sms;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.config.SmsClubProperties;
import com.beautica.notification.sms.SmsClubBalanceClient.Failed;
import com.beautica.notification.sms.SmsClubBalanceClient.Ok;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("SmsClubBalanceMonitor — low-balance and failed-check alerts (phase 669)")
class SmsClubBalanceMonitorTest {

    private final SmsClubBalanceClient client = mock(SmsClubBalanceClient.class);
    private final SmsClubProperties props = new SmsClubProperties();
    private final Logger monitorLogger = (Logger) LoggerFactory.getLogger(SmsClubBalanceMonitor.class);
    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
    private SmsClubBalanceMonitor monitor;

    @BeforeEach
    void setUp() {
        props.setToken("some-token");
        monitor = new SmsClubBalanceMonitor(client, props);
        logAppender.start();
        monitorLogger.addAppender(logAppender);
        monitorLogger.setLevel(Level.INFO);
    }

    @AfterEach
    void tearDown() {
        monitorLogger.detachAppender(logAppender);
    }

    private List<ILoggingEvent> events(Level level) {
        return logAppender.list.stream().filter(e -> e.getLevel() == level).toList();
    }

    @Test
    @DisplayName("299.99 below the 300 threshold logs exactly one ERROR smsclub/balance_low with the amounts")
    void should_logBalanceLowError_when_belowThreshold() {
        monitor.evaluate(new Ok(new BigDecimal("299.99")));

        List<ILoggingEvent> errors = events(Level.ERROR);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).getFormattedMessage())
                .contains("service=smsclub", "op=balance", "reason=balance_low")
                .contains("balance_uah=299.99 threshold_uah=300");
    }

    @Test
    @DisplayName("299.995 is shown floored as 299.99 (never 300.00) in the balance_low detail")
    void should_floorBalanceInDetail_when_justBelowThreshold() {
        monitor.evaluate(new Ok(new BigDecimal("299.995")));

        List<ILoggingEvent> errors = events(Level.ERROR);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).getFormattedMessage()).contains("balance_uah=299.99 ").doesNotContain("300.00");
    }

    @Test
    @DisplayName("R7: Failed(internal, error) logs cause=internal and the exception class name, never its message")
    void should_logErrorClassName_when_failedCarriesException() {
        monitor.evaluate(new Failed("internal", null, new IllegalStateException("secret-message-xyz")));

        List<ILoggingEvent> errors = events(Level.ERROR);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).getFormattedMessage())
                .contains("reason=balance_check_failed", "cause=internal", "error=IllegalStateException")
                .doesNotContain("secret-message-xyz");
    }

    @Test
    @DisplayName("exactly 300.00 is not low: INFO only, no ERROR")
    void should_logInfoOnly_when_balanceEqualsThreshold() {
        monitor.evaluate(new Ok(new BigDecimal("300.00")));

        assertThat(events(Level.ERROR)).isEmpty();
        assertThat(events(Level.INFO)).hasSize(1);
        assertThat(events(Level.INFO).get(0).getFormattedMessage())
                .isEqualTo("sms balance ok balance_uah=300.00 threshold_uah=300");
    }

    @Test
    @DisplayName("Failed(http, 401) logs one ERROR balance_check_failed with http=401")
    void should_logCheckFailedError_when_fetchFailed() {
        monitor.evaluate(new Failed("http", 401));

        List<ILoggingEvent> errors = events(Level.ERROR);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).getFormattedMessage())
                .contains("service=smsclub", "op=balance", "http=401", "reason=balance_check_failed")
                .contains("cause=http");
    }

    @Test
    @DisplayName("a blank token logs one WARN and never calls the client")
    void should_warnAndSkip_when_tokenBlank() {
        props.setToken(" ");

        monitor.check();

        verifyNoInteractions(client);
        assertThat(events(Level.WARN)).hasSize(1);
        assertThat(events(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("balance-alert-enabled=false does nothing")
    void should_doNothing_when_disabled() {
        props.setBalanceAlertEnabled(false);

        monitor.check();

        verifyNoInteractions(client);
        assertThat(logAppender.list).isEmpty();
    }

    @Test
    @DisplayName("check() fetches once and evaluates the result")
    void should_fetchAndEvaluate_when_enabledWithToken() {
        when(client.fetch()).thenReturn(new Ok(new BigDecimal("10")));

        monitor.check();

        verify(client).fetch();
        assertThat(events(Level.ERROR)).hasSize(1);
    }
}
