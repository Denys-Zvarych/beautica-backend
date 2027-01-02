package com.beautica.auth.phoneotp;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.SentryEventCapture;
import com.beautica.common.observability.WatchState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Phone-first hardening B8 — the OTP funnel alert rules (one ERROR per tripped rule, counts only). */
@DisplayName("OtpFunnelMonitor — send-error share, verify ratio, send spike (B8)")
class OtpFunnelMonitorTest {

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private static final Instant NOW = Instant.parse("2027-01-02T12:00:00Z");

    private final PhoneOtpRepository repository = mock(PhoneOtpRepository.class);
    private final WatchState watchState = mock(WatchState.class);
    private final OtpFunnelMonitor monitor =
            new OtpFunnelMonitor(meterRegistry, repository, watchState, Clock.fixed(NOW, ZoneOffset.UTC));
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(OtpFunnelMonitor.class);

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
        recentNumbers(0, 0);
    }

    private void recentNumbers(long numbers, long confirmed) {
        when(repository.recentNumbers(any(), any(), anyInt()))
                .thenReturn(new PhoneOtpRepository.RecentNumbers() {
                    @Override
                    public long getNumbers() {
                        return numbers;
                    }

                    @Override
                    public long getConfirmed() {
                        return confirmed;
                    }
                });
    }

    private void grantClaim() {
        when(watchState.claimAlert(anyString(), any(), any())).thenReturn(true);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    private List<String> errors() {
        return appender.list.stream().filter(e -> e.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** Feeds {@code steps} 10-min snapshots, each adding the given per-step deltas to the running totals. */
    private void feed(int steps, double sendOkPerStep, double errorsPerStep, double verifyOkPerStep,
                      double[] totals) {
        for (int i = 0; i < steps; i++) {
            totals[0] += sendOkPerStep;
            totals[1] += errorsPerStep;
            totals[2] += verifyOkPerStep;
            monitor.record(new OtpFunnelMonitor.Snapshot(totals[0], totals[1], totals[2]));
        }
    }

    @Test
    @DisplayName("should_stayQuiet_when_healthyFunnel")
    void should_stayQuiet_when_healthyFunnel() {
        double[] totals = new double[3];

        feed(OtpFunnelMonitor.SNAPSHOTS_KEPT, 10, 0, 8, totals);

        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("should_logError_when_providerErrorShareAbove20Percent")
    void should_logError_when_providerErrorShareAbove20Percent() {
        double[] totals = new double[3];

        feed(OtpFunnelMonitor.SNAPSHOTS_PER_HOUR + 1, 6, 3, 5, totals);

        assertThat(errors()).anyMatch(m -> m.contains("rule=otp-send-errors"));
    }

    @Test
    @DisplayName("should_logError_when_verifiesBelow30PercentOfSends")
    void should_logError_when_verifiesBelow30PercentOfSends() {
        double[] totals = new double[3];

        feed(OtpFunnelMonitor.SNAPSHOTS_PER_HOUR + 1, 10, 0, 1, totals);

        assertThat(errors()).anyMatch(m -> m.contains("rule=otp-verify-ratio"));
    }

    @Test
    @DisplayName("should_stayQuiet_when_fewerThan20SendsInHour")
    void should_stayQuiet_when_fewerThan20SendsInHour() {
        double[] totals = new double[3];

        feed(OtpFunnelMonitor.SNAPSHOTS_PER_HOUR + 1, 1, 2, 0, totals); // 18 attempts in the hour

        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("should_logError_when_sendsSpikeAbove3xTrailingMean")
    void should_logError_when_sendsSpikeAbove3xTrailingMean() {
        double[] totals = new double[3];
        feed(OtpFunnelMonitor.SNAPSHOTS_PER_HOUR * 4, 5, 0, 5, totals);
        appender.list.clear();

        feed(OtpFunnelMonitor.SNAPSHOTS_PER_HOUR, 40, 0, 40, totals);

        assertThat(errors()).containsExactly(spikeLine(100), spikeLine(135), spikeLine(170), spikeLine(205),
                spikeLine(240));
    }

    private static String spikeLine(int lastHourSends) {
        return "OTP funnel alert rule=otp-send-spike lastHourSends=" + lastHourSends + " trailingHourlyMean=30";
    }

    @Test
    @DisplayName("should_neverLogPhoneOrCode_when_alerting")
    void should_neverLogPhoneOrCode_when_alerting() {
        double[] totals = new double[3];

        feed(OtpFunnelMonitor.SNAPSHOTS_PER_HOUR + 1, 10, 10, 0, totals);

        assertThat(errors()).isNotEmpty().allMatch(m -> !m.contains("+380"));
    }

    @Test
    @DisplayName("should_readTheOtpCounters_when_evaluating")
    void should_readTheOtpCounters_when_evaluating() {
        meterRegistry.counter(PhoneOtpService.SEND_METRIC, "purpose", "registration", "result", "ok").increment(30);
        meterRegistry.counter(PhoneOtpService.SEND_METRIC, "purpose", "registration", "result", "provider_error")
                .increment(30);

        for (int i = 0; i <= OtpFunnelMonitor.SNAPSHOTS_PER_HOUR; i++) {
            if (i == OtpFunnelMonitor.SNAPSHOTS_PER_HOUR) {
                meterRegistry.counter(PhoneOtpService.SEND_METRIC, "purpose", "registration", "result", "ok")
                        .increment(20);
                meterRegistry.counter(PhoneOtpService.SEND_METRIC, "purpose", "guest_booking", "result",
                        "ambiguous").increment(20);
            }
            monitor.evaluate();
        }

        assertThat(errors()).anyMatch(m -> m.contains("rule=otp-send-errors"));
    }

    private static final String NONE_CONFIRMED_LINE = "External call failed service=otp op=funnel http=- "
            + "reason=none_confirmed to=- detail=numbers=3 confirmed=0";

    @Test
    @DisplayName("788: none of 3 numbers confirmed, fewer than 20 sends — one ERROR, 6 h cooldown, 24 h / 20 min window")
    void should_logNoneConfirmed_when_threeNumbersAndNoneConfirmed() {
        recentNumbers(3, 0);
        grantClaim();

        monitor.evaluate();

        assertThat(errors()).containsExactly(NONE_CONFIRMED_LINE);
        verify(repository).recentNumbers(NOW.minus(Duration.ofHours(24)), NOW.minus(Duration.ofMinutes(20)), 3);
        verify(watchState).claimAlert("otp:none_confirmed", NOW, Duration.ofHours(6));
    }

    @Test
    @DisplayName("788: the cooldown refuses the claim — no ERROR")
    void should_stayQuiet_when_cooldownRefusesTheClaim() {
        recentNumbers(3, 0);

        monitor.evaluate();

        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("788: two numbers, or one of three confirmed — no ERROR and no claim")
    void should_notClaim_when_fewerThanThreeNumbersOrOneConfirmed() {
        grantClaim();
        recentNumbers(2, 0);
        monitor.evaluate();
        recentNumbers(3, 1);
        monitor.evaluate();

        assertThat(errors()).isEmpty();
        verifyNoInteractions(watchState);
    }

    @Test
    @DisplayName("788: the old rules give the same lines and run first — a failing read does not lose them")
    void should_logOldRuleLine_when_newReadFails() {
        meterRegistry.counter(PhoneOtpService.SEND_METRIC, "purpose", "registration", "result", "ok").increment(1);
        for (int i = 0; i < OtpFunnelMonitor.SNAPSHOTS_PER_HOUR; i++) {
            monitor.evaluate();
        }
        meterRegistry.counter(PhoneOtpService.SEND_METRIC, "purpose", "registration", "result", "ok").increment(20);
        meterRegistry.counter(PhoneOtpService.SEND_METRIC, "purpose", "registration", "result", "provider_error")
                .increment(20);
        when(repository.recentNumbers(any(), any(), anyInt())).thenThrow(new IllegalStateException("db"));

        assertThatThrownBy(monitor::evaluate).isInstanceOf(IllegalStateException.class);

        assertThat(errors()).containsExactly(
                "OTP funnel alert rule=otp-send-errors lastHourSends=20 lastHourErrors=20",
                "OTP funnel alert rule=otp-verify-ratio lastHourSends=20 lastHourVerified=0");
    }

    @Test
    @DisplayName("788: one Sentry event with service=otp, reason=none_confirmed and no number")
    void should_raiseOneSentryEvent_when_noneConfirmed() {
        recentNumbers(3, 0);
        grantClaim();

        try (SentryEventCapture sentry = SentryEventCapture.attach(logger)) {
            monitor.evaluate();

            assertThat(sentry.forwarded()).singleElement().satisfies(event -> {
                assertThat(event.getTags())
                        .containsEntry(ExternalCallFailure.TAG_SERVICE, "otp")
                        .containsEntry(ExternalCallFailure.TAG_REASON, "none_confirmed");
                assertThat(event.getMessage().getFormatted()).doesNotContain("+380");
            });
        }
    }
}
