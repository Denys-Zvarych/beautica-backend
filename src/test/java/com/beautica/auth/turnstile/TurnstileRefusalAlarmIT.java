package com.beautica.auth.turnstile;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.AbstractIntegrationTest;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.TurnstileRejectedException;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.SentryEventCapture;
import com.beautica.common.observability.SettingRefusalAlarm;
import com.beautica.common.observability.WatchState;
import com.beautica.support.MutableTestClock;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@DisplayName("Turnstile refusal alarm on watch_state (phase 789 D1, REL-40)")
class TurnstileRefusalAlarmIT extends AbstractIntegrationTest {

    private static final String PATH = "/siteverify";
    private static final String TOKEN = "0.tok3n-from-the-widget";

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2027-01-02T10:00:00Z"));
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(SettingRefusalAlarm.class);
    private WireMockServer cloudflare;

    @BeforeEach
    void start() {
        cloudflare = new WireMockServer(options().dynamicPort());
        cloudflare.start();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void stop() {
        logger.detachAppender(logs);
        cloudflare.stop();
    }

    private TurnstileVerifier verifier(boolean enabled) {
        return new TurnstileVerifier(RestClient.builder(), properties(enabled),
                alarm(new WatchState(jdbcTemplate, new SyncTaskExecutor())));
    }

    private TurnstileProperties properties(boolean enabled) {
        TurnstileProperties properties = new TurnstileProperties();
        properties.setEnabled(enabled);
        properties.setSecretKey("0x4AAAAAAA-test-secret");
        properties.setSiteverifyUrl(cloudflare.baseUrl() + PATH);
        properties.setExpectedHostnames(List.of("beautica.app"));
        properties.setExpectedAction("otp_send");
        properties.setReviewExpectedAction("review_submit");
        properties.setReadTimeout(Duration.ofSeconds(3));
        return properties;
    }

    private TurnstileVerifier verifier() {
        return verifier(true);
    }

    private void answer(int status, String body) {
        cloudflare.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    private void solved(String host, String action) {
        answer(200, "{\"success\":true,\"hostname\":\"" + host + "\",\"action\":\"" + action + "\"}");
    }

    private void failed(String code) {
        answer(200, "{\"success\":false,\"error-codes\":[\"" + code + "\"]}");
    }

    private void wrong(String reason) {
        switch (reason) {
            case "wrong_host" -> solved("evil.example", "otp_send");
            case "wrong_action" -> solved("beautica.app", "other");
            default -> failed("invalid-input-response");
        }
    }

    private void refuse(TurnstileVerifier verifier, int times) {
        for (int i = 0; i < times; i++) {
            assertThatThrownBy(() -> verifier.verify(TOKEN, null)).isInstanceOf(TurnstileRejectedException.class)
                    .hasMessage("Verification failed");
        }
    }

    private List<ILoggingEvent> errors() {
        return List.copyOf(logs.list).stream().filter(e -> e.getLevel() == Level.ERROR).toList();
    }

    @ParameterizedTest(name = "{0}: nothing below {1}, one ERROR at {1}")
    @CsvSource({"wrong_host,3", "wrong_action,10", "no_good_token,10"})
    void should_alarmAtTheLimitOfTheReason_when_nothingPasses(String reason, int limit) {
        wrong(reason);
        refuse(verifier(), limit - 1);
        assertThat(errors()).isEmpty();

        refuse(verifier(), 1);
        refuse(verifier(), 1);

        assertThat(errors()).singleElement().satisfies(e -> {
            assertThat(e.getFormattedMessage()).isEqualTo("External call failed service=turnstile op=verify http=- "
                    + "reason=" + reason + " to=- detail=streak=" + limit
                    + " without_any_success page=otp_send");
            assertThat(e.getMDCPropertyMap())
                    .containsEntry(ExternalCallFailure.TAG_SERVICE, "turnstile")
                    .containsEntry(ExternalCallFailure.TAG_REASON, reason);
        });
    }

    @ParameterizedTest(name = "a success resets {0}")
    @CsvSource({"wrong_host,3", "wrong_action,10", "no_good_token,10"})
    void should_startAgain_when_aCheckSucceeds(String reason, int limit) {
        wrong(reason);
        refuse(verifier(), limit - 1);

        solved("beautica.app", "otp_send");
        verifier().verify(TOKEN, null);
        wrong(reason);
        refuse(verifier(), limit - 1);

        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("the count survives a restart: a new verifier and alarm go on where the old ones stopped")
    void should_goOnCounting_when_restartedBetweenRefusals() {
        wrong("wrong_host");
        refuse(verifier(), 2);

        refuse(verifier(), 1);

        assertThat(errors()).hasSize(1);
    }

    @Test
    @DisplayName("pages count apart; one event per reason in 6 h, whichever page")
    void should_keepOneCooldownPerReason_when_bothPagesFail() {
        solved("evil.example", "x");
        TurnstileVerifier verifier = verifier();
        refuse(verifier, 3);
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> verifier.verifyReviewInvite(TOKEN, null))
                    .isInstanceOf(TurnstileRejectedException.class);
        }
        clock.advance(Duration.ofHours(6).minusMinutes(2));
        refuse(verifier, 1);
        assertThat(errors()).hasSize(1);

        clock.advance(Duration.ofMinutes(2));
        assertThatThrownBy(() -> verifier.verifyReviewInvite(TOKEN, null))
                .isInstanceOf(TurnstileRejectedException.class);

        assertThat(errors()).hasSize(2).last().satisfies(e -> assertThat(e.getFormattedMessage())
                .contains("detail=streak=4 without_any_success page=review_submit"));
    }

    @Test
    @DisplayName("refusals older than 72 h do not count")
    void should_forgetOldRefusals_when_windowPassed() {
        wrong("wrong_host");
        refuse(verifier(), 2);
        clock.advance(Duration.ofHours(72).plusSeconds(1));

        refuse(verifier(), 1);

        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("a missing, blank or oversized token is not counted and nothing is written")
    void should_notCount_when_noTokenSent() {
        TurnstileVerifier verifier = verifier();
        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(() -> verifier.verify(null, null)).isInstanceOf(TurnstileRejectedException.class);
            assertThatThrownBy(() -> verifier.verify(" ", null)).isInstanceOf(TurnstileRejectedException.class);
        }
        assertThatThrownBy(() -> verifier.verify("a".repeat(2049), null))
                .isInstanceOf(TurnstileRejectedException.class);

        assertThat(rows()).isZero();
    }

    @ParameterizedTest(name = "{0} is never counted")
    @ValueSource(strings = {"timeout-or-duplicate", "invalid-input-secret", "internal-error"})
    void should_notCount_when_codeIsNotOurSetting(String code) {
        failed(code);

        refuse(verifier(), 12);

        assertThat(rows()).isZero();
        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("Cloudflare down (503) is not counted")
    void should_notCount_when_cloudflareDown() {
        answer(503, "{}");

        for (int i = 0; i < 12; i++) {
            assertThatThrownBy(() -> verifier().verify(TOKEN, null)).isInstanceOf(BusinessException.class);
        }

        assertThat(rows()).isZero();
    }

    @Test
    @DisplayName("Turnstile off: nothing is counted")
    void should_notCount_when_disabled() {
        wrong("wrong_host");

        for (int i = 0; i < 5; i++) {
            verifier(false).verify(TOKEN, null);
        }

        assertThat(rows()).isZero();
    }

    @ParameterizedTest(name = "one Sentry event for {0}")
    @CsvSource({"wrong_host,3", "wrong_action,10", "no_good_token,10"})
    void should_sendOneTaggedSentryEvent_when_limitReached(String reason, int limit) {
        wrong(reason);

        try (SentryEventCapture sentry = SentryEventCapture.attach(logger)) {
            refuse(verifier(), limit + 3);

            assertThat(sentry.forwarded()).singleElement().satisfies(event -> {
                assertThat(event.getTag(ExternalCallFailure.TAG_SERVICE)).isEqualTo("turnstile");
                assertThat(event.getTag(ExternalCallFailure.TAG_REASON)).isEqualTo(reason);
                assertThat(event.getRequest()).as("no request, so no header of any kind").isNull();
            });
        }
    }

    @Test
    @DisplayName("a count of 1000 keeps its digits in the line: the redactor does not read it as a code")
    void should_keepTheCount_when_streakHasFourDigits() {
        SettingRefusalAlarm alarm = alarm(new WatchState(jdbcTemplate, new SyncTaskExecutor()));
        jdbcTemplate.update("INSERT INTO watch_state (name, streak, streak_started_at) VALUES (?, 999, ?)",
                "turnstile:otp_send:wrong_host", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));

        alarm.refused("turnstile", "otp_send", "wrong_host", 3);

        assertThat(errors()).singleElement().satisfies(e -> assertThat(e.getFormattedMessage())
                .endsWith("detail=streak=1000 without_any_success page=otp_send"));
    }

    @Test
    @DisplayName("past the limit the pause is claimed at most once a minute")
    void should_claimOncePerMinute_when_pastTheLimit() {
        WatchState state = spy(new WatchState(jdbcTemplate, new SyncTaskExecutor()));
        SettingRefusalAlarm alarm = alarm(state);

        for (int i = 0; i < 8; i++) {
            alarm.refused("turnstile", "otp_send", "wrong_host", 3);
        }
        verify(state, times(1)).claimAlert(anyString(), any(Instant.class), any(Duration.class));

        clock.advance(Duration.ofMinutes(1));
        alarm.refused("turnstile", "otp_send", "wrong_host", 3);

        verify(state, times(2)).claimAlert(anyString(), any(Instant.class), any(Duration.class));
    }

    @Test
    @DisplayName("successes queue a reset only after a refusal, and once a minute for a second instance")
    void should_resetOnlyWhenAStreakMayBeOpen_when_checksSucceed() {
        WatchState state = spy(new WatchState(jdbcTemplate, new SyncTaskExecutor()));
        SettingRefusalAlarm alarm = alarm(state);
        List<String> reasons = List.of("wrong_host");

        for (int i = 0; i < 5; i++) {
            alarm.passed("turnstile", "otp_send", reasons);
        }
        verify(state, times(1)).submit(any());

        alarm.refused("turnstile", "otp_send", "wrong_host", 3);
        alarm.passed("turnstile", "otp_send", reasons);
        verify(state, times(3)).submit(any());

        clock.advance(Duration.ofMinutes(1));
        alarm.passed("turnstile", "otp_send", reasons);
        verify(state, times(4)).submit(any());
    }

    @Test
    @DisplayName("a reset the queue did not take is tried again by the next success")
    void should_resetAgain_when_queueWasFull() {
        AtomicInteger offered = new AtomicInteger();
        SettingRefusalAlarm alarm = alarm(new WatchState(jdbcTemplate, task -> {
            offered.incrementAndGet();
            throw new TaskRejectedException("full");
        }));

        alarm.passed("turnstile", "otp_send", List.of("wrong_host"));
        alarm.passed("turnstile", "otp_send", List.of("wrong_host"));

        assertThat(offered).hasValue(2);
    }

    @Test
    @DisplayName("a refusal while a reset is being queued is not lost: the next success resets it")
    void should_resetLater_when_refusalArrivesDuringAReset() throws Exception {
        CountDownLatch queuing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Queue<Runnable> queue = new ConcurrentLinkedQueue<>();
        SettingRefusalAlarm alarm = alarm(new WatchState(jdbcTemplate, task -> {
            queue.add(task);
            if (queuing.getCount() > 0) {
                queuing.countDown();
                awaitUninterrupted(release);
            }
        }));
        List<String> reasons = List.of("wrong_host");
        Thread success = new Thread(() -> alarm.passed("turnstile", "otp_send", reasons));
        Thread refusal = new Thread(() -> alarm.refused("turnstile", "otp_send", "wrong_host", 3));

        success.start();
        assertThat(queuing.await(5, TimeUnit.SECONDS)).isTrue();
        refusal.start();
        refusal.join(500);
        release.countDown();
        success.join(5_000);
        refusal.join(5_000);
        alarm.passed("turnstile", "otp_send", reasons);
        queue.forEach(Runnable::run);

        assertThat(jdbcTemplate.queryForObject("SELECT streak FROM watch_state WHERE name = ?", Integer.class,
                "turnstile:otp_send:wrong_host")).isZero();
    }

    @Test
    @DisplayName("the constructor Spring uses hands the alarm on: three wrong hosts raise it")
    void should_countThroughTheSpringConstructor() {
        @SuppressWarnings("unchecked")
        ObjectProvider<SettingRefusalAlarm> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(alarm(new WatchState(jdbcTemplate, new SyncTaskExecutor())));
        wrong("wrong_host");

        refuse(new TurnstileVerifier(RestClient.builder(), properties(true), provider), 3);

        assertThat(errors()).hasSize(1);
    }

    private static void awaitUninterrupted(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private SettingRefusalAlarm alarm(WatchState state) {
        return new SettingRefusalAlarm(state, clock);
    }

    private int rows() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM watch_state WHERE name LIKE 'turnstile%'", Integer.class);
    }
}
