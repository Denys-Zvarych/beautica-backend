package com.beautica.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.notification.repository.DeviceTokenRepository;
import com.beautica.notification.service.PushNotificationService;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.LowLevelHttpRequest;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.FirebaseMessaging;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pins what one push does over the wire: the real {@link FirebaseMessaging} client, the options of
 * {@link FirebaseConfig#buildOptions}, the library's own default {@link HttpTransport} (only the host is
 * rewritten to WireMock, plain HTTP/1.1) and {@link PushNotificationService}'s error handling, including
 * how many requests the library's retries make and how long one failed push holds its thread.
 */
@DisplayName("Firebase transport against a stubbed FCM")
class FirebaseTransportTest {

    private static final String TIMEOUT = "2s";
    private static final String DEVICE_TOKEN = "device-one";
    private static final UUID USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static WireMockServer fcm;

    private final DeviceTokenRepository repository = mock(DeviceTokenRepository.class);
    private final DeviceTokenRepository.DeviceTokenSummary deviceToken =
            mock(DeviceTokenRepository.DeviceTokenSummary.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger serviceLogger = (Logger) LoggerFactory.getLogger(PushNotificationService.class);
    private FirebaseApp app;

    @BeforeAll
    static void startFcm() {
        fcm = new WireMockServer(options().dynamicPort());
        fcm.start();
    }

    @AfterAll
    static void stopFcm() {
        fcm.stop();
    }

    @BeforeEach
    void setUp() {
        fcm.resetAll();
        when(deviceToken.getToken()).thenReturn(DEVICE_TOKEN);
        when(deviceToken.getId()).thenReturn(UUID.fromString("00000000-0000-0000-0000-000000000002"));
        when(repository.findActiveTokenSummaryByUserId(USER_ID)).thenReturn(List.of(deviceToken));
        logs.start();
        serviceLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        serviceLogger.detachAppender(logs);
        if (app != null) {
            app.delete();
        }
    }

    @Test
    @DisplayName("404 UNREGISTERED: the token is removed, nothing is logged as an error")
    void should_deleteToken_when_fcmAnswersUnregistered() {
        stub(fcmError(404, "NOT_FOUND", "UNREGISTERED"));

        push(fcm.baseUrl(), TIMEOUT, TIMEOUT);

        assertTokenDeletedSilently();
    }

    @Test
    @DisplayName("400 INVALID_ARGUMENT: the token is removed, nothing is logged as an error")
    void should_deleteToken_when_fcmAnswersInvalidArgument() {
        stub(fcmError(400, "INVALID_ARGUMENT", "INVALID_ARGUMENT"));

        push(fcm.baseUrl(), TIMEOUT, TIMEOUT);

        assertTokenDeletedSilently();
    }

    @Test
    @DisplayName("401: five attempts, token kept, one error")
    void should_keepTokenAfterFiveAttempts_when_fcmAnswersUnauthorized() {
        stub(fcmError(401, "UNAUTHENTICATED", null));

        Duration elapsed = push(fcm.baseUrl(), TIMEOUT, TIMEOUT);

        assertTokenKeptAndLogged("http=401 reason=unauthenticated");
        assertAttempts(5);
        assertThat(elapsed).isLessThan(Duration.ofSeconds(4));
    }

    @Test
    @DisplayName("403 SENDER_ID_MISMATCH: one attempt, token kept, one error")
    void should_keepToken_when_fcmAnswersSenderIdMismatch() {
        stub(fcmError(403, "PERMISSION_DENIED", "SENDER_ID_MISMATCH"));

        push(fcm.baseUrl(), TIMEOUT, TIMEOUT);

        assertTokenKeptAndLogged("http=403 reason=sender_id_mismatch");
        assertAttempts(1);
    }

    @Test
    @DisplayName("429 QUOTA_EXCEEDED: no retry, token kept, one error")
    void should_keepTokenWithoutRetry_when_fcmAnswersQuotaExceeded() {
        stub(fcmError(429, "RESOURCE_EXHAUSTED", "QUOTA_EXCEEDED"));

        Duration elapsed = push(fcm.baseUrl(), TIMEOUT, TIMEOUT);

        report("429", elapsed);
        assertTokenKeptAndLogged("http=429 reason=quota_exceeded");
        assertAttempts(1);
        assertThat(elapsed).isLessThan(Duration.ofSeconds(4));
    }

    @Test
    @DisplayName("503: the library retries with back-off, token kept, one error")
    void should_keepTokenAfterLibraryRetries_when_fcmAnswersUnavailable() {
        stub(fcmError(503, "UNAVAILABLE", "UNAVAILABLE"));

        Duration elapsed = push(fcm.baseUrl(), TIMEOUT, TIMEOUT);

        report("503", elapsed);
        assertTokenKeptAndLogged("http=503 reason=unavailable");
        assertAttempts(5);
        // Back-off 0.5 + 1 + 2 + 4 s.
        assertThat(elapsed).isBetween(Duration.ofMillis(7_400), Duration.ofSeconds(11));
    }

    @Test
    @DisplayName("500 without an error code: token kept, one error")
    void should_keepToken_when_fcmErrorHasNoCode() {
        stub(aResponse().withStatus(500).withBody("oops"));

        push(fcm.baseUrl(), TIMEOUT, TIMEOUT);

        assertTokenKeptAndLogged("http=500 reason=internal");
        assertAttempts(1);
    }

    @Test
    @DisplayName("a slow answer: one attempt, reason=deadline_exceeded (D5)")
    void should_failAtReadTimeoutWithoutRetry_when_fcmAnswersTooSlowly() {
        stub(aResponse().withStatus(200).withBody("{\"name\":\"late\"}").withFixedDelay(8_000));

        Duration elapsed = push(fcm.baseUrl(), TIMEOUT, TIMEOUT);

        report("read timeout (2s)", elapsed);
        assertTokenKeptAndLogged("http=- reason=deadline_exceeded");
        assertAttempts(1);
        assertThat(elapsed).isBetween(Duration.ofMillis(1_900), Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("no TCP answer: the connect timeout applies, reason=deadline_exceeded")
    void should_failAtConnectTimeout_when_fcmIsUnreachable() {
        // Non-routable address: the TCP connect gets no answer. Read timeout is far longer on purpose.
        // Probed first: judged by elapsed time, a cold JVM on a network that refuses at once would fail the test.
        Assumptions.assumeTrue(connectGetsNoAnswer("10.255.255.1", 81), "network refuses the address at once");

        Duration elapsed = push("http://10.255.255.1:81", "500ms", "10s");

        report("connect timeout (500ms)", elapsed);
        assertThat(elapsed).isLessThan(Duration.ofSeconds(5));
        assertTokenKeptAndLogged("http=- reason=deadline_exceeded");
    }

    @Test
    @DisplayName("a refused connection stays reason=unknown (D5)")
    void should_keepTokenWithUnknownReason_when_connectionIsRefused() {
        push("http://127.0.0.1:1", TIMEOUT, TIMEOUT);

        assertTokenKeptAndLogged("http=- reason=unknown");
    }

    private Duration push(String baseUrl, String connectTimeout, String readTimeout) {
        var config = new FirebaseConfig();
        ReflectionTestUtils.setField(config, "connectTimeout", connectTimeout);
        ReflectionTestUtils.setField(config, "readTimeout", readTimeout);
        FirebaseOptions built = config.buildOptions(new FakeCredentials());
        app = FirebaseApp.initializeApp(built.toBuilder()
                .setProjectId("beautica-test")
                .setHttpTransport(new RedirectingTransport(built.getHttpTransport(), baseUrl))
                .build(), "transport-test-" + UUID.randomUUID());
        var service = new PushNotificationService(
                FirebaseMessaging.getInstance(app)::send, repository, Clock.systemUTC());

        long start = System.nanoTime();
        service.sendToDevices(USER_ID, List.of(deviceToken), "title", "body", Map.of());
        return Duration.ofNanos(System.nanoTime() - start);
    }

    private static boolean connectGetsNoAnswer(String host, int port) {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 500);
            return false;
        } catch (SocketTimeoutException e) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void stub(ResponseDefinitionBuilder response) {
        fcm.stubFor(post(anyUrl()).willReturn(response));
    }

    private static ResponseDefinitionBuilder fcmError(int http, String status, String fcmCode) {
        String details = fcmCode == null ? "" : """
                ,"details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"%s"}]"""
                .formatted(fcmCode);
        return aResponse()
                .withStatus(http)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"error":{"code":%d,"message":"stubbed","status":"%s"%s}}""".formatted(http, status, details));
    }

    private void assertTokenDeletedSilently() {
        verify(repository).deleteByUserIdAndTokenIn(USER_ID, List.of(DEVICE_TOKEN));
        assertThat(errors()).isEmpty();
        assertAttempts(1);
    }

    private void assertTokenKeptAndLogged(String expected) {
        verify(repository, never()).deleteByUserIdAndTokenIn(any(), any());
        assertThat(errors()).singleElement().asString().contains(expected);
    }

    private static void assertAttempts(int count) {
        fcm.verify(count, postRequestedFor(anyUrl()));
    }

    private List<String> errors() {
        return logs.list.stream()
                .filter(event -> event.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private static void report(String scenario, Duration elapsed) {
        LoggerFactory.getLogger(FirebaseTransportTest.class)
                .info("one failed push, {}: {} ms", scenario, elapsed.toMillis());
    }

    /** No key: hands out a placeholder access token, also on the library's refresh after a 401. */
    private static final class FakeCredentials extends GoogleCredentials {
        @Override
        public AccessToken refreshAccessToken() {
            return new AccessToken("fake", Date.from(Instant.now().plus(Duration.ofHours(1))));
        }
    }

    /** Sends every request to {@code baseUrl} through the transport the library would have used. */
    private static final class RedirectingTransport extends HttpTransport {
        private final HttpTransport delegate;
        private final String baseUrl;

        private RedirectingTransport(HttpTransport delegate, String baseUrl) {
            this.delegate = delegate;
            this.baseUrl = baseUrl;
        }

        @Override
        public boolean supportsMethod(String method) throws IOException {
            return delegate.supportsMethod(method);
        }

        @Override
        protected LowLevelHttpRequest buildRequest(String method, String url) throws IOException {
            try {
                Method build = HttpTransport.class.getDeclaredMethod("buildRequest", String.class, String.class);
                build.setAccessible(true);
                return (LowLevelHttpRequest) build.invoke(delegate, method, baseUrl + URI.create(url).getRawPath());
            } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
                throw new IOException("Cannot redirect the request", e);
            }
        }
    }
}
