package com.beautica.notification.sms;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.SmsClubProperties;
import com.beautica.notification.sms.SmsClubBalanceClient.Ok;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 669 QA — end-to-end contract of the balance alert (real client over WireMock + real monitor):
 * every failure kind maps to one {@code balance_check_failed} ERROR with Sentry MDC tags, the token never reaches any
 * log record (message, args, MDC, throwable) at any level, and the low-balance line carries numbers only.
 */
@DisplayName("SMSClub balance alert — failure kinds, Sentry tags, token never logged (phase 669)")
class SmsClubBalanceAlertContractTest {

    private static final String TOKEN = "qa-balance-secret-token-7f3a";
    private static final String PATH = "/sms/balance";
    private static final String OK_BODY = "{\"success_request\":{\"info\":{\"money\":\"%s\",\"currency\":\"UAH\"}}}";
    /** Generous so a cold JVM / loaded CI runner never turns a normal stubbed response into a timeout. */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    /** Only the slow-provider test uses this; its stub delays 10x longer, so the timeout always fires first. */
    private static final Duration SHORT_READ_TIMEOUT = Duration.ofMillis(300);
    private static final int SLOW_PROVIDER_DELAY_MS = 3000;

    private WireMockServer wireMock;
    private SmsClubProperties props;
    private SmsClubBalanceMonitor monitor;
    private ListAppender<ILoggingEvent> logAppender;
    private Logger rootLogger;
    private Level previousLevel;

    @BeforeEach
    void setUp() {
        wireMock = new WireMockServer(options().dynamicPort());
        wireMock.start();
        props = new SmsClubProperties();
        props.setToken(TOKEN);
        props.setBalanceUrl(wireMock.baseUrl() + PATH);
        props.setReadTimeout(READ_TIMEOUT);
        monitor = new SmsClubBalanceMonitor(new SmsClubBalanceClient(RestClient.builder(), props), props);

        rootLogger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        previousLevel = rootLogger.getLevel();
        logAppender = new ListAppender<>();
        // ROOT receives records from every thread in the test JVM while the assertions iterate the list, so the
        // list itself must be thread-safe: each iteration then walks a consistent snapshot.
        logAppender.list = new CopyOnWriteArrayList<>();
        logAppender.start();
        rootLogger.addAppender(logAppender);
        rootLogger.setLevel(Level.TRACE);
    }

    @AfterEach
    void tearDown() {
        rootLogger.detachAppender(logAppender);
        rootLogger.setLevel(previousLevel);
        wireMock.stop();
    }

    private void stub(int status, String body) {
        wireMock.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    private List<ILoggingEvent> events(Level level) {
        return logAppender.list.stream().filter(e -> e.getLevel() == level).toList();
    }

    private void assertTokenInNoRecord() {
        for (ILoggingEvent e : logAppender.list) {
            String everything = e.getFormattedMessage() + "|" + e.getMessage() + "|"
                    + Arrays.toString(e.getArgumentArray()) + "|" + e.getMDCPropertyMap() + "|"
                    + (e.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(e.getThrowableProxy()));
            assertThat(everything).as("log record at %s from %s", e.getLevel(), e.getLoggerName())
                    .doesNotContain(TOKEN);
        }
    }

    static Stream<Arguments> failureKinds() {
        return Stream.of(
                Arguments.of("HTTP 500", 500, "{\"error\":\"boom\"}", "cause=http", "http=500"),
                Arguments.of("HTTP 503", 503, "<html>down</html>", "cause=http", "http=503"),
                Arguments.of("HTTP 404", 404, "{}", "cause=http", "http=404"),
                Arguments.of("HTTP 429", 429, "{}", "cause=http", "http=429"),
                Arguments.of("empty body", 200, "", "cause=unparseable", "http=-"),
                Arguments.of("JSON null", 200, "null", "cause=unparseable", "http=-"),
                Arguments.of("non-numeric money", 200, String.format(OK_BODY, "abc"), "cause=unparseable", "http=-"),
                Arguments.of("boolean money", 200,
                        "{\"success_request\":{\"info\":{\"money\":true}}}", "cause=unparseable", "http=-"),
                Arguments.of("success_request absent", 200, "{\"error_request\":{\"code\":1}}",
                        "cause=unparseable", "http=-"),
                Arguments.of("truncated JSON", 200, "{\"success_request\":{\"info\":", "cause=unparseable", "http=-"),
                Arguments.of("USD currency", 200,
                        "{\"success_request\":{\"info\":{\"money\":\"5\",\"currency\":\"USD\"}}}",
                        "cause=unexpected_currency", "http=-"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("failureKinds")
    @DisplayName("each failure kind logs exactly one ERROR balance_check_failed with Sentry tags, no token anywhere")
    void should_logOneCheckFailedError_when_fetchFailsWithKind(
            String kind, int status, String body, String expectedCause, String expectedHttp) {
        stub(status, body);

        monitor.check();

        List<ILoggingEvent> errors = events(Level.ERROR);
        assertThat(errors).as("ERROR lines for %s", kind).hasSize(1);
        ILoggingEvent error = errors.get(0);
        assertThat(error.getFormattedMessage())
                .contains("service=smsclub", "op=balance", expectedHttp, "reason=balance_check_failed", expectedCause);
        assertThat(error.getMDCPropertyMap())
                .containsEntry(ExternalCallFailure.TAG_SERVICE, "smsclub")
                .containsEntry(ExternalCallFailure.TAG_REASON, "balance_check_failed");
        assertTokenInNoRecord();
    }

    @Test
    @DisplayName("a response slower than the read timeout logs balance_check_failed cause=timeout, no token")
    void should_logCheckFailedTimeout_when_providerIsSlow() {
        wireMock.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                .withFixedDelay(SLOW_PROVIDER_DELAY_MS).withBody(String.format(OK_BODY, "1000"))));
        props.setReadTimeout(SHORT_READ_TIMEOUT);
        SmsClubBalanceMonitor shortTimeout = new SmsClubBalanceMonitor(
                new SmsClubBalanceClient(RestClient.builder(), props), props);

        shortTimeout.check();

        List<ILoggingEvent> errors = events(Level.ERROR);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).getFormattedMessage()).contains("reason=balance_check_failed", "cause=timeout");
        assertThat(errors.get(0).getMDCPropertyMap()).containsEntry(ExternalCallFailure.TAG_REASON,
                "balance_check_failed");
        assertTokenInNoRecord();
    }

    @Test
    @DisplayName("connection refused logs balance_check_failed cause=io (not timeout), no token")
    void should_logCheckFailedIo_when_connectionRefused() throws Exception {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }
        props.setBalanceUrl("http://127.0.0.1:" + closedPort + PATH);
        SmsClubBalanceMonitor refused = new SmsClubBalanceMonitor(
                new SmsClubBalanceClient(RestClient.builder(), props), props);

        refused.check();

        List<ILoggingEvent> errors = events(Level.ERROR);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).getFormattedMessage()).contains("reason=balance_check_failed", "cause=io");
        assertTokenInNoRecord();
    }

    @Test
    @DisplayName("balance below threshold: one ERROR balance_low, Sentry tags set, detail is numbers only")
    void should_logBalanceLowWithTagsAndNumbersOnly_when_belowThreshold() {
        stub(200, String.format(OK_BODY, "12.5"));

        monitor.check();

        List<ILoggingEvent> errors = events(Level.ERROR);
        assertThat(errors).hasSize(1);
        ILoggingEvent error = errors.get(0);
        assertThat(error.getMDCPropertyMap())
                .containsEntry(ExternalCallFailure.TAG_SERVICE, "smsclub")
                .containsEntry(ExternalCallFailure.TAG_REASON, "balance_low");
        assertThat(error.getFormattedMessage())
                .contains("service=smsclub", "op=balance", "http=-", "reason=balance_low", "to=-")
                .matches(".*detail=balance_uah=\\d+\\.\\d{2} threshold_uah=\\d+(\\.\\d+)?$");
        assertThat(error.getFormattedMessage()).contains("balance_uah=12.50 threshold_uah=300");
        assertTokenInNoRecord();
    }

    @Test
    @DisplayName("balance just above the threshold (300.01) logs INFO only, no ERROR")
    void should_notAlert_when_balanceJustAboveThreshold() {
        stub(200, String.format(OK_BODY, "300.01"));

        monitor.check();

        assertThat(events(Level.ERROR)).isEmpty();
        assertThat(events(Level.INFO)).anyMatch(e -> e.getFormattedMessage()
                .equals("sms balance ok balance_uah=300.01 threshold_uah=300"));
        assertTokenInNoRecord();
    }

    @Test
    @DisplayName("balance equal to a custom threshold is not low (strict <), fractional threshold honoured")
    void should_notAlert_when_balanceEqualsCustomThreshold() {
        props.setBalanceAlertThresholdUah(new BigDecimal("150.50"));
        stub(200, String.format(OK_BODY, "150.50"));

        monitor.check();

        assertThat(events(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("zero balance alerts balance_low")
    void should_alert_when_balanceIsZero() {
        stub(200, String.format(OK_BODY, "0"));

        monitor.check();

        assertThat(events(Level.ERROR)).hasSize(1);
        assertThat(events(Level.ERROR).get(0).getFormattedMessage()).contains("reason=balance_low");
    }

    @Test
    @DisplayName("blank token: exactly one WARN, no ERROR, and no HTTP request reaches the provider")
    void should_warnOnceAndMakeNoHttpCall_when_tokenBlank() {
        props.setToken("   ");

        monitor.check();

        assertThat(events(Level.WARN)).hasSize(1);
        assertThat(events(Level.ERROR)).isEmpty();
        wireMock.verify(0, postRequestedFor(urlEqualTo(PATH)));
    }

    @Test
    @DisplayName("null token behaves like a blank one: one WARN, no HTTP call")
    void should_warnOnceAndMakeNoHttpCall_when_tokenNull() {
        props.setToken(null);

        monitor.check();

        assertThat(events(Level.WARN)).hasSize(1);
        wireMock.verify(0, postRequestedFor(urlEqualTo(PATH)));
    }

    @Test
    @DisplayName("alert disabled: no HTTP request, no log line")
    void should_makeNoHttpCall_when_alertDisabled() {
        props.setBalanceAlertEnabled(false);

        monitor.check();

        wireMock.verify(0, postRequestedFor(urlEqualTo(PATH)));
        assertThat(logAppender.list).noneMatch(e -> e.getLoggerName().contains("SmsClubBalanceMonitor"));
    }

    @Test
    @DisplayName("client maps a 200 with a numeric money to Ok through the real stack")
    void should_returnOk_when_realStackReadsBalance() {
        stub(200, String.format(OK_BODY, "812.18"));

        var result = new SmsClubBalanceClient(RestClient.builder(), props).fetch();

        assertThat(result).isEqualTo(new Ok(new BigDecimal("812.18")));
    }
}
