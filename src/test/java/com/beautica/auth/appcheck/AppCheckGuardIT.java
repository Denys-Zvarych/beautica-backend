package com.beautica.auth.appcheck;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.auth.registration.AbstractPhoneIdentityIT;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.RefusalAlarm;
import com.beautica.common.observability.SentryEventCapture;
import com.beautica.common.observability.WatchState;
import com.beautica.common.web.RequestIdFilter;
import io.sentry.Sentry;
import io.sentry.SentryEvent;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.jsonwebtoken.JwtBuilder;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.IOException;
import java.io.StringWriter;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.timeout;

/**
 * B514 (AUTH-54) — App Check in ENFORCE on {@code POST /auth/register/phone/otp/send}, against a WireMock JWKS
 * serving a test RSA key ({@link AppCheckTestTokens}). The per-IP OTP bucket runs at its production capacity (3) so
 * the filter-before-guard order is observable. Also pins the {@link RequireAppCheck} path ledger.
 */
@TestPropertySource(properties = {
        "app.rate-limit.otp-send-capacity=3",
        "app.auth.app-check.mode=ENFORCE",
        "app.auth.app-check.project-number=" + AppCheckTestTokens.PROJECT_NUMBER,
        "app.auth.app-check.app-ids=" + AppCheckTestTokens.APP_ID,
        "app.auth.app-check.jwks-min-refetch-interval=0s"})
@DisplayName("App Check ENFORCE on the registration OTP send (B514, AUTH-54)")
class AppCheckGuardIT extends AbstractPhoneIdentityIT {

    private static final String JWKS_PATH = "/v1/jwks";
    private static final WireMockServer JWKS = startJwksStub();

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private AppCheckJwks appCheckJwks;

    @Autowired
    @Qualifier("watchStateExecutor")
    private TaskExecutor watchStateExecutor;

    private static final String APP_VERSION = "1.18.0+24";

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    private static WireMockServer startJwksStub() {
        WireMockServer server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        server.start();
        stubJwksUp(server);
        return server;
    }

    private static void stubJwksUp(WireMockServer server) {
        server.stubFor(get(urlEqualTo(JWKS_PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(AppCheckTestTokens.jwksJson())));
    }

    @DynamicPropertySource
    static void jwksUrl(DynamicPropertyRegistry registry) {
        registry.add("app.auth.app-check.jwks-url", () -> "http://localhost:" + JWKS.port() + JWKS_PATH);
    }

    /** Phase 793: this class tests a check that blocks, so it starts from "proven". */
    @BeforeEach
    void startProven() {
        AppCheckProofTestSupport.prove(jdbcTemplate, appCheckProofs);
    }

    /** Waits until every queued count is written (one FIFO thread), so none lands in the next test. */
    @AfterEach
    void drainWatchState() {
        await().atMost(Duration.ofSeconds(10))
                .until(() -> ((ThreadPoolTaskExecutor) watchStateExecutor).getThreadPoolExecutor().getQueue().isEmpty());
        CompletableFuture.runAsync(() -> { }, watchStateExecutor).orTimeout(10, TimeUnit.SECONDS).join();
    }

    @AfterEach
    void restoreJwks() {
        JWKS.resetAll();
        stubJwksUp(JWKS);
    }

    private ResponseEntity<String> sendWithToken(String phone, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.set(AppCheckGuard.HEADER, token);
        }
        return post(SEND_URL, Map.of("phone", phone), headers);
    }

    private double counter(String result) {
        var counter = meterRegistry.find(AppCheckGuard.METRIC).tag("result", result).tag("mode", "ENFORCE")
                .tag("endpoint", "POST " + SEND_URL).counter();
        return counter == null ? 0 : counter.count();
    }

    static Stream<Arguments> rejectedTokens() {
        Instant now = Instant.now();
        UnaryOperator<JwtBuilder> expired = b -> b.expiration(Date.from(now.minusSeconds(5)));
        return Stream.of(
                Arguments.of("missing", null),
                Arguments.of("bad signature", AppCheckTestTokens.signedByForeignKey(now)),
                Arguments.of("expired", AppCheckTestTokens.token(now, expired)),
                Arguments.of("wrong aud", AppCheckTestTokens.token(now, b -> b.audience().single("projects/1"))),
                Arguments.of("sub not in app-ids",
                        AppCheckTestTokens.token(now, b -> b.subject(AppCheckTestTokens.OTHER_APP_ID))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectedTokens")
    @DisplayName("a missing or invalid App Check token is 403 APP_CHECK_FAILED and no code is stored or sent")
    void should_return403AndSendNothing_when_tokenMissingOrInvalid(String label, String token) {
        String phone = newPhone();

        ResponseEntity<String> response = sendWithToken(phone, token);

        assertThat(response.getStatusCode()).as(label).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(json(response).at("/data/code").asText()).isEqualTo("APP_CHECK_FAILED");
        assertThat(response.getBody()).doesNotContain(phone);
        verify(otpSmsSender, never()).send(anyString(), anyString());
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM phone_otps WHERE phone = ?",
                Integer.class, phone)).isZero();
    }

    @Test
    @DisplayName("a valid App Check token lets the code go out and counts a valid check")
    void should_sendCodeAndCountValid_when_tokenValid() {
        String phone = newPhone();
        double validBefore = counter("valid");

        ResponseEntity<String> response = sendWithToken(phone, AppCheckTestTokens.valid(Instant.now()));

        assertThat(response.getStatusCode()).as("body: %s", response.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(lastCodeSentTo(phone)).matches("\\d{6}");
        assertThat(counter("valid")).isEqualTo(validBefore + 1);
    }

    @Test
    @DisplayName("a valid token with a landline is 400 PHONE_NOT_UA_MOBILE and no SMS")
    void should_return400PhoneNotUaMobileWithoutSms_when_validTokenButLandline() {
        ResponseEntity<String> response = sendWithToken("+380441234567", AppCheckTestTokens.valid(Instant.now()));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).at("/data/code").asText()).isEqualTo("PHONE_NOT_UA_MOBILE");
        verify(otpSmsSender, never()).send(anyString(), anyString());
    }

    @Test
    @DisplayName("with Google's keys down and nothing cached the send is 503 APP_CHECK_UNAVAILABLE")
    void should_return503Unavailable_when_jwksDownAndCacheEmpty() {
        appCheckJwks.clearCacheForTest();
        JWKS.resetAll();
        JWKS.stubFor(get(urlEqualTo(JWKS_PATH)).willReturn(aResponse().withStatus(500)));
        String phone = newPhone();

        ResponseEntity<String> response = sendWithToken(phone, AppCheckTestTokens.valid(Instant.now()));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(json(response).at("/data/code").asText()).isEqualTo("APP_CHECK_UNAVAILABLE");
        verify(otpSmsSender, never()).send(anyString(), anyString());
    }

    @Test
    @DisplayName("an exhausted per-IP bucket answers 429 before App Check runs")
    void should_answer429BeforeAppCheck_when_perIpBucketExhausted() {
        double missingBefore = counter("missing");
        for (int i = 0; i < 3; i++) {
            assertThat(sendWithToken(newPhone(), null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }

        ResponseEntity<String> fourth = sendWithToken(newPhone(), null);

        assertThat(fourth.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(counter("missing")).as("the 429 never reached the guard").isEqualTo(missingBefore + 3);
    }

    @Test
    @DisplayName("@RequireAppCheck sits exactly on the SMS-sending endpoints: B514 + B516 OTP sends and both B520 "
            + "invite creates")
    void should_pinRequireAppCheckLedger_to_smsSendingEndpoints() {
        Set<String> annotated = new TreeSet<>();
        handlerMapping.getHandlerMethods().forEach((info, method) -> {
            if (method.hasMethodAnnotation(RequireAppCheck.class)) {
                info.getMethodsCondition().getMethods().forEach(httpMethod ->
                        info.getPatternValues().forEach(path -> annotated.add(httpMethod + " " + path)));
            }
        });

        assertThat(annotated).containsExactly(
                "POST /api/v1/auth/invite",
                "POST /api/v1/auth/register/phone/otp/send",
                "POST /api/v1/salons/{salonId}/invite",
                "POST /api/v1/users/me/phone/otp/send");
    }

    // ── B516 (AUTH-54): add / change phone, forgot / change password by SMS ────

    private static final String USER_PHONE_SEND_URL = "/api/v1/users/me/phone/otp/send";
    private static final String FORGOT_URL = "/api/v1/auth/forgot-password";
    private static final String CHANGE_OTP_URL = "/api/v1/users/me/change-password/request-otp";

    @Test
    @DisplayName("B516: add-phone send without a token -> 403 APP_CHECK_FAILED, no SMS; with a valid token -> 200")
    void should_gateUserPhoneSend_when_enforce() {
        String email = newEmail();
        seedUser("CLIENT", email, true, null, null);
        String token = accessToken(email);
        String phone = newPhone();

        ResponseEntity<String> rejected = postAs(token, USER_PHONE_SEND_URL, Map.of("phone", phone));
        HttpHeaders withToken = bearer(token);
        withToken.set(AppCheckGuard.HEADER, AppCheckTestTokens.valid(Instant.now()));
        ResponseEntity<String> accepted = post(USER_PHONE_SEND_URL, Map.of("phone", phone), withToken);

        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(json(rejected).at("/data/code").asText()).isEqualTo("APP_CHECK_FAILED");
        assertThat(accepted.getStatusCode()).as("body: %s", accepted.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(smsCountTo(phone)).isEqualTo(1);
    }

    @Test
    @DisplayName("B516: forgot by a registered or an unknown phone without a token -> the same 403, no SMS")
    void should_answerSame403_when_forgotByPhoneWithoutToken() {
        String registered = newPhone();
        seedUser("CLIENT", null, false, registered, null);

        ResponseEntity<String> known = post(FORGOT_URL, Map.of("identifier", registered));
        ResponseEntity<String> unknown = post(FORGOT_URL, Map.of("identifier", newPhone()));

        assertThat(known.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(withoutRequestId(known)).as("only the per-request id differs").isEqualTo(withoutRequestId(unknown));
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(otpSmsSender, never()).send(anyString(), anyString());
    }

    private JsonNode withoutRequestId(ResponseEntity<String> response) {
        ObjectNode body = (ObjectNode) json(response);
        body.remove("requestId");
        return body;
    }

    @Test
    @DisplayName("B516: forgot by email without a token is unchanged (200, emailed code)")
    void should_answer200_when_forgotByEmailWithoutToken() {
        String email = newEmail();
        seedUser("CLIENT", email, true, newPhone(), null);

        ResponseEntity<String> response = post(FORGOT_URL, Map.of("email", email));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendPasswordResetOtpEmail(any(), anyString());
    }

    @Test
    @DisplayName("B516: change-password by SMS without a token -> 403, no SMS; by email without a token -> 200")
    void should_gateOnlySmsBranch_when_changePasswordWithoutToken() {
        String smsPhone = newPhone();
        seedUser("CLIENT", null, false, smsPhone, null);
        String emailPhone = newPhone();
        seedUser("CLIENT", newEmail(), true, emailPhone, null);

        ResponseEntity<String> sms = postAs(accessToken(smsPhone), CHANGE_OTP_URL, Map.of());
        ResponseEntity<String> mail = postAs(accessToken(emailPhone), CHANGE_OTP_URL, Map.of());

        assertThat(sms.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(json(sms).at("/data/code").asText()).isEqualTo("APP_CHECK_FAILED");
        assertThat(mail.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(otpSmsSender, never()).send(anyString(), anyString());
    }

    // ── 796 D2: the good way of a password by SMS ──────────────────────────────

    private static final String VERIFY_RESET_URL = "/api/v1/auth/verify-password-reset-otp";
    private static final String RESET_URL = "/api/v1/auth/reset-password";
    private static final String NEW_PASSWORD = "N3w!Passw0rd#x";

    /** A token of its own (fresh jti) on top of {@code headers}, as the app sends a limited-use one. */
    private static HttpHeaders withFreshToken(HttpHeaders headers) {
        headers.set(AppCheckGuard.HEADER,
                AppCheckTestTokens.token(Instant.now(), b -> b.id(UUID.randomUUID().toString())));
        return headers;
    }

    private double validCount(String path) {
        var counter = meterRegistry.find(AppCheckGuard.METRIC).tag("result", "valid").tag("mode", "ENFORCE")
                .tag("endpoint", "POST " + path).counter();
        return counter == null ? 0 : counter.count();
    }

    /** The code from the SMS, the reset ticket, the new password, then sign-in: only the new password works. */
    private void finishPasswordBySms(String phone) {
        ResponseEntity<String> verified =
                post(VERIFY_RESET_URL, Map.of("identifier", phone, "code", lastCodeSentTo(phone)));
        assertThat(verified.getStatusCode()).as("verify body: %s", verified.getBody()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> reset = post(RESET_URL, Map.of(
                "resetTicket", json(verified).at("/data/resetTicket").asText(), "newPassword", NEW_PASSWORD));

        assertThat(reset.getStatusCode()).as("reset body: %s", reset.getBody()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> login = post(LOGIN_URL, Map.of("identifier", phone, "password", NEW_PASSWORD));
        assertThat(login.getStatusCode()).as("login body: %s", login.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(login).at("/data/accessToken").asText()).isNotBlank();
        assertThat(post(LOGIN_URL, Map.of("identifier", phone, "password", PASSWORD)).getStatusCode())
                .as("the old password is dead").isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("796 D2: forgot by phone with a valid token -> SMS code -> new password -> sign-in with it")
    void should_signInWithNewPassword_when_forgotBySmsWithValidToken() {
        String phone = newPhone();
        seedUser("CLIENT", null, false, phone, null);
        double validBefore = validCount(FORGOT_URL);

        ResponseEntity<String> forgot = post(FORGOT_URL, Map.of("identifier", phone), withFreshToken(new HttpHeaders()));

        assertThat(forgot.getStatusCode()).as("forgot body: %s", forgot.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(validCount(FORGOT_URL)).as("the guard checked this request").isEqualTo(validBefore + 1);
        assertThat(smsCountTo(phone)).isEqualTo(1);
        finishPasswordBySms(phone);
    }

    @Test
    @DisplayName("796 D2: change password by SMS with a valid token -> code -> new password -> sign-in with it")
    void should_signInWithNewPassword_when_changePasswordBySmsWithValidToken() {
        String phone = newPhone();
        seedUser("CLIENT", null, false, phone, null);
        String access = accessToken(phone);
        double validBefore = validCount(CHANGE_OTP_URL);

        ResponseEntity<String> request = post(CHANGE_OTP_URL, Map.of(), withFreshToken(bearer(access)));

        assertThat(request.getStatusCode()).as("request body: %s", request.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(validCount(CHANGE_OTP_URL)).as("the guard checked this request").isEqualTo(validBefore + 1);
        assertThat(smsCountTo(phone)).isEqualTo(1);
        finishPasswordBySms(phone);
    }

    // ── 786 (REL-37): the refusal alarm ─────────────────────────────────────

    private ResponseEntity<String> sendRefused(String phone, String appVersion) {
        HttpHeaders headers = new HttpHeaders();
        if (appVersion != null) {
            headers.set(RequestIdFilter.APP_VERSION_HEADER, appVersion);
        }
        return post(SEND_URL, Map.of("phone", phone), headers);
    }

    private static final AtomicInteger BASELINE_IPS = new AtomicInteger();

    /** Another client address per call, so a baseline never spends a test's (or another baseline's) budget of 3. */
    private static String baselineIp() {
        return "172.16.0." + BASELINE_IPS.incrementAndGet();
    }

    /** The refusal body of an untouched request from another client address. */
    private JsonNode refusalBaseline() {
        return withoutRequestId(postFrom(baselineIp(), SEND_URL, Map.of("phone", newPhone())));
    }

    /** The 200 body of an untouched request with a valid token from another client address. */
    private JsonNode acceptedBaseline() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(AppCheckGuard.HEADER, AppCheckTestTokens.valid(Instant.now()));
        ResponseEntity<String> response =
                postBehindHop(baselineIp(), "100.64.0.1", SEND_URL, Map.of("phone", newPhone()), headers);
        assertThat(response.getStatusCode()).as("body: %s", response.getBody()).isEqualTo(HttpStatus.OK);
        return withoutRequestId(response);
    }

    private static SentryEventCapture captureAlarms() {
        return SentryEventCapture.attach((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(RefusalAlarm.class));
    }

    private static String serialized(SentryEvent event) throws IOException {
        StringWriter out = new StringWriter();
        Sentry.getCurrentScopes().getOptions().getSerializer().serialize(event, out);
        return out.toString();
    }

    @Test
    @DisplayName("786: three tokenless sends from one build are 403 each, unchanged, and raise one scrubbed Sentry event")
    void should_raiseOneSentryEvent_when_oneBuildIsRefusedThreeTimes() throws IOException {
        String phone = newPhone();
        try (SentryEventCapture sentry = captureAlarms()) {
            JsonNode baseline = refusalBaseline();
            for (int i = 0; i < 2; i++) {
                ResponseEntity<String> response = sendRefused(phone, APP_VERSION);
                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(withoutRequestId(response)).isEqualTo(baseline);
            }
            drainWatchState();
            assertThat(sentry.forwarded()).isEmpty();

            assertThat(withoutRequestId(sendRefused(phone, APP_VERSION))).isEqualTo(baseline);
            drainWatchState();

            assertThat(sentry.forwarded()).singleElement().satisfies(event -> {
                assertThat(event.getTags())
                        .containsEntry(ExternalCallFailure.TAG_SERVICE, "app-check")
                        .containsEntry(ExternalCallFailure.TAG_REASON, "all_refused");
                assertThat(event.getMessage().getFormatted())
                        .contains("detail=build=24 result=missing streak=3 last_ok=never last_ok_any=never");
            });
            assertThat(serialized(sentry.forwarded().get(0)))
                    .doesNotContain(phone, phone.substring(1), clientIp(), "127.0.0.1",
                            AppCheckGuard.HEADER, HttpHeaders.AUTHORIZATION);
        }
    }

    @Test
    @DisplayName("786: three tokenless sends without X-App-Version raise nothing (unknown build needs 30)")
    void should_raiseNoEvent_when_buildUnknownAndOnlyThreeRefusals() {
        try (SentryEventCapture sentry = captureAlarms()) {
            for (int i = 0; i < 3; i++) {
                assertThat(sendRefused(newPhone(), null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            }
            drainWatchState();

            assertThat(sentry.forwarded()).isEmpty();
            assertThat(jdbcTemplate.queryForObject("SELECT streak FROM watch_state WHERE name = 'app-check:other'",
                    Integer.class)).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("786 D9: three refused password resets (transaction rolled back) are still counted: one event")
    void should_raiseOneEvent_when_passwordResetRefusedThreeTimes() {
        String registered = newPhone();
        seedUser("CLIENT", null, false, registered, null);
        HttpHeaders headers = new HttpHeaders();
        headers.set(RequestIdFilter.APP_VERSION_HEADER, APP_VERSION);
        try (SentryEventCapture sentry = captureAlarms()) {
            for (int i = 0; i < 3; i++) {
                assertThat(post(FORGOT_URL, Map.of("identifier", registered), headers).getStatusCode())
                        .isEqualTo(HttpStatus.FORBIDDEN);
            }
            drainWatchState();

            assertThat(sentry.forwarded()).hasSize(1);
        }
    }

    @Test
    @DisplayName("786: a valid token is counted as a pass of its build and leaves the proof row of its app id")
    void should_writeProofRow_when_validTokenFirstUse() {
        AppCheckProofTestSupport.clear(jdbcTemplate, appCheckProofs);
        HttpHeaders headers = new HttpHeaders();
        headers.set(AppCheckGuard.HEADER, AppCheckTestTokens.token(Instant.now(), b -> b.id("proof-jti")));
        headers.set(RequestIdFilter.APP_VERSION_HEADER, APP_VERSION);

        assertThat(post(SEND_URL, Map.of("phone", newPhone()), headers).getStatusCode()).isEqualTo(HttpStatus.OK);
        drainWatchState();

        assertThat(jdbcTemplate.queryForList("SELECT name FROM watch_state WHERE ok_count = 1 ORDER BY name",
                String.class))
                .containsExactly("app-check-proof:" + AppCheckTestTokens.APP_ID, "app-check:24");
    }

    @Test
    @DisplayName("786: when watch_state cannot be written the 200 and the 403 are unchanged, one WARN each, and "
            + "the next write works")
    void should_keepAnswer_when_watchStateTableUnavailable() {
        JsonNode baseline = refusalBaseline();
        JsonNode okBaseline = acceptedBaseline();
        drainWatchState();
        jdbcTemplate.execute("ALTER TABLE watch_state RENAME TO watch_state_gone");
        ListAppender<ILoggingEvent> logs = watchStateLogs();
        try {
            ResponseEntity<String> refused = sendRefused(newPhone(), APP_VERSION);
            drainWatchState();
            assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(withoutRequestId(refused)).isEqualTo(baseline);
            assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(1);

            ResponseEntity<String> accepted = sendWithToken(newPhone(),
                    AppCheckTestTokens.token(Instant.now(), b -> b.id(UUID.randomUUID().toString())));
            drainWatchState();
            assertThat(accepted.getStatusCode()).as("body: %s", accepted.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(withoutRequestId(accepted)).isEqualTo(okBaseline);
            assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(2);
        } finally {
            jdbcTemplate.execute("ALTER TABLE watch_state_gone RENAME TO watch_state");
            detach(logs);
        }

        sendRefused(newPhone(), APP_VERSION);
        drainWatchState();

        assertThat(refusedCountOfBuild24()).as("only the write after the table came back").isEqualTo(1);
    }

    @Test
    @DisplayName("786: when the watch queue is full the 200 and the 403 are unchanged, one WARN each, and the next "
            + "write works")
    void should_keepAnswer_when_watchQueueFull() throws InterruptedException {
        JsonNode baseline = refusalBaseline();
        JsonNode okBaseline = acceptedBaseline();
        drainWatchState();
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        watchStateExecutor.execute(() -> {
            busy.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(busy.await(5, TimeUnit.SECONDS)).isTrue();
        ListAppender<ILoggingEvent> logs = watchStateLogs();
        try {
            for (int i = 0; i < 200; i++) {
                watchStateExecutor.execute(() -> { });
            }

            ResponseEntity<String> refused = sendRefused(newPhone(), APP_VERSION);

            assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(withoutRequestId(refused)).isEqualTo(baseline);
            assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(1);

            ResponseEntity<String> accepted = sendWithToken(newPhone(),
                    AppCheckTestTokens.token(Instant.now(), b -> b.id(UUID.randomUUID().toString())));

            assertThat(accepted.getStatusCode()).as("body: %s", accepted.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(withoutRequestId(accepted)).isEqualTo(okBaseline);
            assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(2);
        } finally {
            release.countDown();
            detach(logs);
        }
        drainWatchState();

        sendRefused(newPhone(), APP_VERSION);
        drainWatchState();

        assertThat(refusedCountOfBuild24()).as("only the write after the queue had room").isEqualTo(1);
    }

    private int refusedCountOfBuild24() {
        return jdbcTemplate.queryForObject("SELECT refused_count FROM watch_state WHERE name = 'app-check:24'",
                Integer.class);
    }

    private static ListAppender<ILoggingEvent> watchStateLogs() {
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(WatchState.class)).addAppender(logs);
        return logs;
    }

    private static void detach(ListAppender<ILoggingEvent> logs) {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(WatchState.class)).detachAppender(logs);
    }

    // ── B520 (AUTH-54): staff invite create, both endpoints ──────────────────

    private static final String AUTH_INVITE_URL = "/api/v1/auth/invite";

    static Stream<Arguments> inviteCreateEndpoints() {
        return Stream.of(Arguments.of("POST /auth/invite", false), Arguments.of("POST /salons/{id}/invite", true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("inviteCreateEndpoints")
    @DisplayName("B520: invite create without an App Check token -> 403 APP_CHECK_FAILED, no invite row, no SMS row")
    void should_return403AndPersistNothing_when_inviteCreateHasNoToken(String label, boolean salonScoped) {
        String ownerEmail = newEmail();
        UUID salonId = seedOwnerWithSalon(ownerEmail);
        String invited = newPhone();
        String token = accessToken(ownerEmail);
        Timestamp requestStart = jdbcTemplate.queryForObject("SELECT clock_timestamp()", Timestamp.class);

        ResponseEntity<String> response = postAs(token, inviteUrl(salonScoped, salonId),
                Map.of("phone", invited, "salonId", salonId.toString()));

        assertThat(response.getStatusCode()).as("%s body: %s", label, response.getBody())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(json(response).at("/data/code").asText()).isEqualTo("APP_CHECK_FAILED");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM invite_tokens WHERE salon_id = ?",
                Integer.class, salonId)).isZero();
        assertThat(inviteOutboxRowsOf(salonId, requestStart))
                .as("%s: no INVITE outbox row for this salon's invites or written by this request", label).isZero();
    }

    /**
     * INVITE outbox rows of THIS test: rows whose aggregate (the invite_tokens id) belongs to {@code salonId}, plus any
     * INVITE row written since {@code since} (DB clock) — the latter still catches a row enqueued without its invite.
     */
    private int inviteOutboxRowsOf(UUID salonId, Timestamp since) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notification_outbox WHERE event_type = 'INVITE' "
                + "AND (aggregate_id IN (SELECT id FROM invite_tokens WHERE salon_id = ?) OR created_at >= ?)",
                Integer.class, salonId, since);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("inviteCreateEndpoints")
    @DisplayName("B520: invite create with a valid App Check token -> 201 and one invite row")
    void should_return201_when_inviteCreateHasValidToken(String label, boolean salonScoped) {
        String ownerEmail = newEmail();
        UUID salonId = seedOwnerWithSalon(ownerEmail);
        HttpHeaders headers = bearer(accessToken(ownerEmail));
        headers.set(AppCheckGuard.HEADER, AppCheckTestTokens.valid(Instant.now()));

        ResponseEntity<String> response = post(inviteUrl(salonScoped, salonId),
                Map.of("phone", newPhone(), "salonId", salonId.toString()), headers);

        assertThat(response.getStatusCode()).as("%s body: %s", label, response.getBody())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM invite_tokens WHERE salon_id = ?",
                Integer.class, salonId)).isEqualTo(1);
        assertThat(inviteOutboxRowsOf(salonId, Timestamp.from(Instant.now().plusSeconds(3600))))
                .as("%s: the salon-scoped count sees this invite's one SMS row (the 403 case's query is live)", label)
                .isEqualTo(1);
    }

    private static String inviteUrl(boolean salonScoped, UUID salonId) {
        return salonScoped ? "/api/v1/salons/" + salonId + "/invite" : AUTH_INVITE_URL;
    }

    private UUID seedOwnerWithSalon(String ownerEmail) {
        UUID ownerId = seedUser("SALON_OWNER", ownerEmail, true, null, null);
        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO salons (id, owner_id, name, is_active, created_at, updated_at, city_id) "
                + "VALUES (?, ?, ?, true, NOW(), NOW(), ?)", salonId, ownerId, "App Check Salon", testCityId());
        return salonId;
    }
}
