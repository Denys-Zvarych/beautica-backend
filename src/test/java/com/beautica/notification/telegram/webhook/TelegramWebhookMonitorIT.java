package com.beautica.notification.telegram.webhook;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.AbstractIntegrationTest;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.SentryEventCapture;
import com.beautica.common.observability.WatchState;
import com.beautica.config.TelegramMode;
import com.beautica.config.TelegramProperties;
import com.beautica.support.MutableTestClock;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.SyncTaskExecutor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

@DisplayName("TelegramWebhookMonitor — getWebhookInfo against WireMock (phase 789 D3, REL-40)")
class TelegramWebhookMonitorIT extends AbstractIntegrationTest {

    private static final String BOT_TOKEN = "123456:SECRET-bot-token-value";
    private static final String PATH = "/bot" + BOT_TOKEN + "/getWebhookInfo";
    private static final String TELEGRAM_TEXT = "Wrong response from the webhook: 403 Forbidden bot999:LEAKED-token";

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2027-01-02T10:00:00Z"));
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private Level previousLevel;
    private WireMockServer telegram;

    @BeforeEach
    void start() {
        telegram = new WireMockServer(options().dynamicPort());
        telegram.start();
        previousLevel = root.getLevel();
        root.setLevel(Level.DEBUG);
        logs.start();
        root.addAppender(logs);
    }

    @AfterEach
    void stop() {
        root.detachAppender(logs);
        root.setLevel(previousLevel);
        telegram.stop();
    }

    private TelegramWebhookMonitor monitor(boolean enabled, TelegramMode mode) {
        TelegramProperties properties = new TelegramProperties(enabled, mode, BOT_TOKEN, "beautica_test_bot",
                "s".repeat(32), "http://localhost:" + telegram.port(), Duration.ofMinutes(30), List.of());
        return new TelegramWebhookMonitor(properties, new WatchState(jdbcTemplate, new SyncTaskExecutor()), clock,
                Duration.ofMinutes(15));
    }

    private TelegramWebhookMonitor monitor() {
        return monitor(true, TelegramMode.LIVE);
    }

    private void answer(int status, String body) {
        telegram.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    private void info(long pending, Long errorAgeSeconds, String message) {
        String error = errorAgeSeconds == null ? "" : ",\"last_error_date\":"
                + (clock.instant().getEpochSecond() - errorAgeSeconds) + ",\"last_error_message\":\"" + message + "\"";
        answer(200, "{\"ok\":true,\"result\":{\"url\":\"https://api.example/hook\",\"pending_update_count\":"
                + pending + error + "}}");
    }

    private List<ILoggingEvent> errors() {
        return List.copyOf(logs.list).stream()
                .filter(e -> e.getLevel() == Level.ERROR && e.getFormattedMessage().startsWith("External call"))
                .toList();
    }

    private void assertNoSecretLogged() {
        // The stub server logs what it serves, and the base class logs the test name: neither is the application.
        assertThat(List.copyOf(logs.list)).filteredOn(e -> !e.getLoggerName().contains("wiremock")
                        && !e.getLoggerName().startsWith("org.eclipse.jetty")
                        && !e.getLoggerName().equals(getClass().getName()))
                .allSatisfy(e -> {
                    String all = e.getFormattedMessage() + (e.getThrowableProxy() == null ? ""
                            : ThrowableProxyUtil.asString(e.getThrowableProxy()));
                    assertThat(all).doesNotContain("SECRET-bot-token").doesNotContain("LEAKED");
                });
    }

    @Test
    @DisplayName("deliveries fine: nothing")
    void should_stayQuiet_when_webhookFine() {
        info(0, null, null);
        TelegramWebhookMonitor monitor = monitor();

        monitor.check();
        monitor.check();

        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("one bad check nothing, two one ERROR with the HTTP number only; then quiet for 6 h")
    void should_alarmOnce_when_twoChecksInARowAreBad() {
        TelegramWebhookMonitor monitor = monitor();
        info(4, 60L, TELEGRAM_TEXT);
        monitor.check();
        assertThat(errors()).isEmpty();

        clock.advance(Duration.ofMinutes(15));
        info(4, 60L, TELEGRAM_TEXT);
        monitor.check();
        monitor.check();

        assertThat(errors()).singleElement().satisfies(e -> assertThat(e.getFormattedMessage()).isEqualTo(
                "External call failed service=telegram op=webhook http=403 reason=webhook_failing to=- "
                        + "detail=pending=4"));
        assertNoSecretLogged();

        clock.advance(Duration.ofHours(6));
        info(4, 60L, TELEGRAM_TEXT);
        monitor.check();
        assertThat(errors()).hasSize(2);
    }

    @Test
    @DisplayName("a certificate error has no HTTP number: http=-, nothing of the text")
    void should_omitHttp_when_errorIsNotAnHttpAnswer() {
        TelegramWebhookMonitor monitor = monitor();
        info(1, 60L, "SSL error {error:14090086:certificate verify failed} LEAKED");

        monitor.check();
        monitor.check();

        assertThat(errors()).singleElement().satisfies(e -> assertThat(e.getFormattedMessage())
                .contains("http=- reason=webhook_failing"));
        assertNoSecretLogged();
    }

    @ParameterizedTest(name = "pending={0}, error age={1}s: nothing")
    @CsvSource({"0,60", "5,901"})
    void should_stayQuiet_when_nothingWaitingOrErrorOld(long pending, long ageSeconds) {
        TelegramWebhookMonitor monitor = monitor();
        info(pending, ageSeconds, TELEGRAM_TEXT);

        monitor.check();
        monitor.check();
        monitor.check();

        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("a good check between two bad ones starts the count again")
    void should_startAgain_when_aGoodCheckFollows() {
        TelegramWebhookMonitor monitor = monitor();
        info(4, 60L, TELEGRAM_TEXT);
        monitor.check();
        info(0, null, null);
        monitor.check();
        info(4, 60L, TELEGRAM_TEXT);
        monitor.check();

        assertThat(errors()).isEmpty();
    }

    @ParameterizedTest(name = "{0} {1}: no crash, not counted, no token in the log")
    @CsvSource(delimiter = '|', value = {
            "401|{\"ok\":false,\"description\":\"Unauthorized LEAKED\"}|http_401",
            "200|{\"ok\":true,\"result\":\"LEAKED\"}|unreadable_response",
            "200|<html>LEAKED</html>|unreadable_response"})
    void should_skipTheCheck_when_answerUnusable(int status, String body, String reason) {
        TelegramWebhookMonitor monitor = monitor();
        answer(status, body);

        assertThatCode(() -> {
            monitor.check();
            monitor.check();
        }).doesNotThrowAnyException();

        assertThat(errors()).singleElement().satisfies(e -> assertThat(e.getFormattedMessage())
                .isEqualTo("External call failed service=telegram op=webhook_info http=" + status + " reason=" + reason
                        + " to=- detail=-"));
        assertThat(jdbcTemplate.queryForList("SELECT name FROM watch_state WHERE name LIKE 'telegram%'", String.class))
                .containsExactly("telegram-alarm:webhook_info");
        assertNoSecretLogged();
    }

    @Test
    @DisplayName("token revoked: ten checks one ERROR and nine WARN; after 6 h a second ERROR")
    void should_errorOncePer6h_when_everyCallFails() {
        TelegramWebhookMonitor monitor = monitor();
        answer(401, "{\"ok\":false}");

        for (int i = 0; i < 10; i++) {
            monitor.check();
        }

        assertThat(errors()).hasSize(1);
        assertThat(List.copyOf(logs.list)).filteredOn(e -> e.getLevel() == Level.WARN
                && e.getFormattedMessage().startsWith("event=telegram_webhook_info")).hasSize(9)
                .allSatisfy(e -> assertThat(e.getFormattedMessage())
                        .isEqualTo("event=telegram_webhook_info outcome=failed reason=http_401 http=401"));

        clock.advance(Duration.ofHours(6));
        monitor.check();

        assertThat(errors()).hasSize(2);
        assertNoSecretLogged();
    }

    @Test
    @DisplayName("a timeout is logged by class name only: no exception, no token; the bad count stays")
    void should_logClassNameOnly_when_callTimesOut() {
        TelegramWebhookMonitor monitor = monitor();
        telegram.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withFixedDelay(6_000)));

        assertThatCode(monitor::check).doesNotThrowAnyException();

        assertThat(errors()).singleElement().satisfies(e -> {
            assertThat(e.getFormattedMessage()).contains("op=webhook_info http=- reason=timeout");
            assertThat(e.getThrowableProxy()).isNull();
        });
        assertNoSecretLogged();
    }

    @Test
    @DisplayName("Telegram off or captured: no call")
    void should_notCall_when_offOrCaptured() {
        monitor(false, TelegramMode.LIVE).check();
        monitor(true, TelegramMode.CAPTURE).check();

        telegram.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    @DisplayName("one Sentry event with both tags")
    void should_sendOneTaggedSentryEvent_when_webhookFailing() {
        TelegramWebhookMonitor monitor = monitor();
        info(4, 60L, TELEGRAM_TEXT);

        try (SentryEventCapture sentry =
                     SentryEventCapture.attach((Logger) LoggerFactory.getLogger(TelegramWebhookMonitor.class))) {
            monitor.check();
            monitor.check();

            assertThat(sentry.forwarded()).singleElement().satisfies(event -> {
                assertThat(event.getTag(ExternalCallFailure.TAG_SERVICE)).isEqualTo("telegram");
                assertThat(event.getTag(ExternalCallFailure.TAG_REASON)).isEqualTo("webhook_failing");
                assertThat(event.getRequest()).isNull();
            });
        }
    }

    @Test
    @DisplayName("D5: a failed call between two bad checks neither counts nor resets")
    void should_keepTheBadCount_when_aCallFailsInBetween() {
        TelegramWebhookMonitor monitor = monitor();
        info(4, 60L, TELEGRAM_TEXT);
        monitor.check();
        answer(500, "{}");
        monitor.check();
        assertThat(errors()).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(line -> line.contains("webhook_failing"));

        info(4, 60L, TELEGRAM_TEXT);
        monitor.check();

        assertThat(errors()).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(line -> line.contains("webhook_failing")).hasSize(1);
    }
}
