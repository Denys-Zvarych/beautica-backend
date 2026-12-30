package com.beautica.contract;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.social.apple.AppleAuthClient;
import com.beautica.auth.social.apple.AppleCallException;
import com.beautica.auth.social.apple.AppleClientSecretFactory;
import com.beautica.auth.turnstile.TurnstileVerifier;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ServiceUnavailableMessages;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.SmsConfig;
import com.beautica.config.TurbosmsProperties;
import com.beautica.media.service.CloudflareCachePurger;
import com.beautica.notification.mail.BrevoApiMailSender;
import com.beautica.notification.mail.BrevoTransientMailException;
import com.beautica.notification.sms.SmsClubBalanceClient;
import com.beautica.notification.sms.SmsDeliveryAmbiguousException;
import com.beautica.notification.sms.SmsService;
import com.beautica.notification.telegram.TelegramDeliveryException;
import com.beautica.notification.telegram.TelegramMessenger;
import com.beautica.support.MutableTestClock;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Phase 704 (D3) — every provider call as the provider sees it, made by the application's own client beans (Boot's
 * {@code RestClient.Builder}, its mapper and the production request factories), and what each client does today with
 * an answer it did not expect. SMSClub is compared as exact text, the others as content. Holds only the cells the
 * provider unit classes do not already cover with the real wiring.
 */
@TestPropertySource(properties = {
        "beautica.sms.mode=smsclub",
        "app.booking.sms.enabled=true",
        "app.sms.smsclub.token=smsclub-704-token",
        "app.sms.smsclub.sender-name=Beauty",
        "app.sms.smsclub.lifetime-minutes=60",
        "app.sms.smsclub.balance-alert-enabled=false",
        "app.sms.turbosms.token=turbosms-704-token",
        "app.sms.turbosms.sender-name=Beautica",
        "app.mail.transport=brevo-api",
        "app.mail.logo-url=https://beautica.app/email/logo.png",
        "app.mail.brevo-api.api-key=brevo-704-key",
        "app.mail.brevo-api.read-timeout=5s",
        "app.mail.brevo-api.send-with-attachments-read-timeout=1s",
        "app.telegram.enabled=true",
        "app.telegram.mode=live",
        "app.telegram.bot-username=beautica_test_bot",
        "app.cloudflare-cdn.zone-id=zone-704",
        "app.cloudflare-cdn.purge-token=cloudflare-704-token",
        "app.cloudflare-cdn.allow-custom-api-base-url=true",
        "app.turnstile.enabled=true",
        "app.turnstile.secret-key=turnstile-test-aaaaaaaaaaaa",
        "app.turnstile.expected-hostnames=beautica.app",
        "app.turnstile.expected-action=otp_send"})
@Timeout(60)
@Import(ProviderWireBaselineIT.StandingClockConfig.class)
@DisplayName("Phase 704 — provider calls as the provider sees them")
class ProviderWireBaselineIT extends AbstractIntegrationTest {

    private static final WireMockServer PROVIDERS = started();
    private static final String BOT_TOKEN = "704704704:" + "x".repeat(35);

    private static final String SMS_SEND = "/smsclub/sms/send";
    private static final String SMS_BALANCE = "/smsclub/sms/balance";
    private static final String TURBO_SEND = "/turbosms/message/send.json";
    private static final String BREVO_SEND = "/brevo/v3/smtp/email";
    private static final String TELEGRAM_SEND = "/bot" + BOT_TOKEN + "/sendMessage";
    private static final String PURGE = "/cloudflare/client/v4/zones/zone-704/purge_cache";
    private static final String SITEVERIFY = "/turnstile/v0/siteverify";
    private static final String APPLE_TOKEN = "/apple/auth/token";
    private static final String APPLE_REVOKE = "/apple/auth/revoke";

    private static final String JSON_TYPE = "application/json";
    private static final String FORM_TYPE = "application/x-www-form-urlencoded";

    private static final String PHONE = "+380500000704";
    private static final String SMS_TEXT = "Ваш код 704704";
    private static final String RECIPIENT = "recorded-704@beautica.test";
    private static final String MEDIA_URL = "https://media.beautica.app/k/704.jpg";
    private static final AtomicLong CHATS = new AtomicLong(704_000L);

    /** The answers no provider should send; each client's reaction to them is pinned below. */
    enum Bad {
        BROKEN_JSON(JSON_TYPE, "{\"success\":tr"),
        HTML_PAGE("text/html", "<html><body>Maintenance</body></html>"),
        EMPTY_BODY(JSON_TYPE, "");

        private final String contentType;
        private final String body;

        Bad(String contentType, String body) {
            this.contentType = contentType;
            this.body = body;
        }
    }

    /** Phase 771: the clock stands still, so the second edge-cache clearing never falls into a {@code verify(1, …)}. */
    @TestConfiguration
    static class StandingClockConfig {
        @Bean
        MutableTestClock systemClock() {
            return new MutableTestClock(Instant.now());
        }
    }

    @Autowired @Qualifier("smsClubService") private SmsService smsClub;
    @Autowired private SmsClubBalanceClient balanceClient;
    @Autowired private ObjectProvider<RestClient.Builder> restClientBuilders;
    @Autowired private TurbosmsProperties turbosmsProperties;
    @Autowired private JavaMailSender mailSender;
    @Autowired private TelegramMessenger telegram;
    @Autowired private CloudflareCachePurger purger;
    @Autowired private TurnstileVerifier turnstile;
    @Autowired private AppleAuthClient apple;
    @Autowired private MeterRegistry meterRegistry;

    @MockitoBean private AppleClientSecretFactory appleSecrets;

    @DynamicPropertySource
    static void providerUrls(DynamicPropertyRegistry registry) {
        registry.add("app.sms.smsclub.base-url", () -> url(SMS_SEND));
        registry.add("app.sms.smsclub.balance-url", () -> url(SMS_BALANCE));
        registry.add("app.sms.turbosms.base-url", () -> url(TURBO_SEND));
        registry.add("app.mail.brevo-api.base-url", () -> url("/brevo"));
        registry.add("app.telegram.api-base-url", () -> "http://localhost:" + PROVIDERS.port());
        registry.add("app.telegram.bot-token", () -> BOT_TOKEN);
        registry.add("app.telegram.webhook-secret", () -> "w".repeat(64));
        registry.add("app.cloudflare-cdn.api-base-url", () -> url("/cloudflare/client/v4"));
        registry.add("app.turnstile.siteverify-url", () -> url(SITEVERIFY));
        registry.add("app.auth.social.apple.token-url", () -> url(APPLE_TOKEN));
        registry.add("app.auth.social.apple.revoke-url", () -> url(APPLE_REVOKE));
    }

    @AfterAll
    static void stopProviders() {
        PROVIDERS.stop();
    }

    @BeforeEach
    void resetProviders() {
        PROVIDERS.resetAll();
        when(appleSecrets.create(anyString())).thenReturn("apple-704-client-secret");
    }

    // ── SMSClub send ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("SMSClub send: the request is this exact text; a good answer with unknown fields is success")
    void should_sendExactText_when_smsClubSends() {
        answer(SMS_SEND, 200, "{\"success_request\":{\"info\":{\"106\":\"380500000704\"},\"added_later\":1},"
                + "\"added_later\":{\"a\":[1]}}");

        assertThatCode(() -> smsClub.send(PHONE, SMS_TEXT)).doesNotThrowAnyException();

        PROVIDERS.verify(1, postRequestedFor(urlEqualTo(SMS_SEND))
                .withHeader("Authorization", equalTo("Bearer smsclub-704-token"))
                .withHeader("Content-Type", equalTo(JSON_TYPE))
                .withHeader("Accept", equalTo(JSON_TYPE))
                .withRequestBody(equalTo("{\"phone\":[\"380500000704\"],\"src_addr\":\"Beauty\","
                        + "\"message\":\"Ваш код 704704\",\"lifetime\":60}")));
    }

    // ── SMSClub balance ──────────────────────────────────────────────────────

    @Test
    @DisplayName("SMSClub balance: exact request, good answer with unknown fields is read")
    void should_readBalance_when_smsClubAnswers() {
        answer(SMS_BALANCE, 200, "{\"success_request\":{\"info\":{\"money\":\"812.18\",\"currency\":\"UAH\","
                + "\"credit\":0}},\"added_later\":true}");

        assertThat(balanceClient.fetch()).isEqualTo(new SmsClubBalanceClient.Ok(new BigDecimal("812.18")));

        PROVIDERS.verify(1, postRequestedFor(urlEqualTo(SMS_BALANCE))
                .withHeader("Authorization", equalTo("Bearer smsclub-704-token"))
                .withHeader("Content-Type", equalTo(JSON_TYPE))
                .withHeader("Accept", equalTo(JSON_TYPE))
                .withRequestBody(equalTo("[]")));
    }

    @ParameterizedTest
    @EnumSource(value = Bad.class, names = {"BROKEN_JSON", "EMPTY_BODY"})
    @DisplayName("SMSClub balance: broken JSON or an empty body is «unparseable»")
    void should_returnUnparseable_when_balanceAnswerIsBad(Bad bad) {
        answer(SMS_BALANCE, 200, bad);

        assertThat(balanceClient.fetch()).isEqualTo(new SmsClubBalanceClient.Failed("unparseable", null));
    }

    // ── TurboSMS ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("TurboSMS: exact request through SmsConfig's factory and Boot's builder; unknown fields are success")
    void should_sendRequest_when_turbosmsSends() {
        answer(TURBO_SEND, 200, "{\"response_status\":\"OK\",\"added_later\":{\"a\":1}}");

        assertThatCode(() -> turbosms().send(PHONE, SMS_TEXT)).doesNotThrowAnyException();

        PROVIDERS.verify(1, postRequestedFor(urlEqualTo(TURBO_SEND))
                .withHeader("Authorization", equalTo("Bearer turbosms-704-token"))
                .withHeader("Content-Type", equalTo(JSON_TYPE))
                .withoutHeader("Accept")
                .withRequestBody(equalToJson("{\"recipients\":[\"+380500000704\"],"
                        + "\"sms\":{\"sender\":\"Beautica\",\"text\":\"Ваш код 704704\"}}")));
    }

    @ParameterizedTest
    @EnumSource(Bad.class)
    @DisplayName("TurboSMS: today any 2xx is success — the body is never read")
    void should_succeed_when_turbosmsAnswerIsBad(Bad bad) {
        answer(TURBO_SEND, 200, bad);

        assertThatCode(() -> turbosms().send(PHONE, SMS_TEXT)).doesNotThrowAnyException();
    }

    private SmsService turbosms() {
        return new SmsConfig().turbosmsService(restClientBuilders.getObject(), turbosmsProperties);
    }

    // ── Brevo, mail and attachment ───────────────────────────────────────────

    @Test
    @DisplayName("Brevo mail: exact request; a good answer with an unknown field is accepted")
    void should_sendMail_when_brevoAccepts() throws Exception {
        answer(BREVO_SEND, 201, "{\"messageId\":\"<704@beautica>\",\"added_later\":[1]}");

        assertThatCode(() -> mailSender.send(mail(false))).doesNotThrowAnyException();

        assertThat(mailSender).isInstanceOf(BrevoApiMailSender.class);
        PROVIDERS.verify(1, brevoRequest().withRequestBody(equalToJson("""
                {"sender":{"email":"noreply@beautica.app","name":"Beautica"},
                 "to":[{"email":"recorded-704@beautica.test"}],
                 "subject":"Нове бронювання",
                 "htmlContent":"<p>704</p>"}
                """)));
    }

    @Test
    @DisplayName("Brevo attachment: exact request with the file as base64; unknown field accepted")
    void should_sendAttachment_when_brevoAccepts() throws Exception {
        answer(BREVO_SEND, 201, "{\"messageId\":\"<704@beautica>\",\"added_later\":[1]}");

        assertThatCode(() -> mailSender.send(mail(true))).doesNotThrowAnyException();

        String content = Base64.getEncoder().encodeToString("%PDF-704".getBytes(StandardCharsets.US_ASCII));
        PROVIDERS.verify(1, brevoRequest().withRequestBody(equalToJson("""
                {"sender":{"email":"noreply@beautica.app","name":"Beautica"},
                 "to":[{"email":"recorded-704@beautica.test"}],
                 "subject":"Нове бронювання",
                 "htmlContent":"<p>704</p>",
                 "attachment":[{"name":"attachment-1.pdf","content":"%s"}]}
                """.formatted(content))));
    }

    @ParameterizedTest
    @EnumSource(Bad.class)
    @DisplayName("Brevo: a 2xx is accepted whatever the body; one ERROR line says the answer was unreadable")
    void should_accept_when_brevoAcceptedAnswerIsUnreadable(Bad bad) throws Exception {
        answer(BREVO_SEND, 201, bad);

        for (boolean attachment : new boolean[] {false, true}) {
            PROVIDERS.resetRequests();

            assertAcceptedAsUnreadable(mail(attachment), "attachment=" + attachment);
        }
    }

    @Test
    @DisplayName("Brevo: status 201 at once, then a body slower than the read timeout, is accepted")
    void should_accept_when_brevoAcceptedBodyStalls() throws Exception {
        PROVIDERS.stubFor(post(urlEqualTo(BREVO_SEND)).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", JSON_TYPE).withBody("{\"messageId\":\"<704@beautica>\"}")
                .withChunkedDribbleDelay(20, 8_000))); // headers leave with the first chunk, after 400 ms

        assertAcceptedAsUnreadable(mail(true), "stalled body");
    }

    private void assertAcceptedAsUnreadable(MimeMessage message, String description) {
        Logger logger = (Logger) LoggerFactory.getLogger(BrevoApiMailSender.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        double accepted = brevoSuccessCount();

        try {
            assertThatCode(() -> mailSender.send(message)).as(description).doesNotThrowAnyException();
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(brevoSuccessCount() - accepted).as(description).isEqualTo(1.0);
        assertThat(appender.list).filteredOn(e -> e.getLevel() == Level.ERROR).as(description)
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("External call failed service=brevo-api op=send http=201 "
                        + "reason=unreadable_response to=- detail=-");
        PROVIDERS.verify(1, postRequestedFor(urlEqualTo(BREVO_SEND)));
    }

    private double brevoSuccessCount() {
        return meterRegistry.counter("notification.mail.brevo_api.requests", "outcome", "success").count();
    }

    @Test
    @DisplayName("Brevo attachment: slower than the attachment read timeout is TRANSIENT")
    void should_throwTransient_when_brevoAttachmentTimesOut() throws Exception {
        PROVIDERS.stubFor(post(urlEqualTo(BREVO_SEND)).willReturn(aResponse().withStatus(201).withFixedDelay(3_000)));

        assertThatThrownBy(() -> mailSender.send(mail(true))).isInstanceOf(BrevoTransientMailException.class)
                .hasMessageStartingWith("Brevo API I/O failure");
    }

    private RequestPatternBuilder brevoRequest() {
        return postRequestedFor(urlEqualTo(BREVO_SEND))
                .withHeader("api-key", equalTo("brevo-704-key"))
                .withHeader("Content-Type", equalTo(JSON_TYPE))
                .withHeader("Accept", equalTo(JSON_TYPE));
    }

    private MimeMessage mail(boolean attachment) throws Exception {
        MimeMessage message = mailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
        helper.setFrom("noreply@beautica.app");
        helper.setTo(RECIPIENT);
        helper.setSubject("Нове бронювання");
        helper.setText("<p>704</p>", true);
        if (attachment) {
            helper.addAttachment("attachment-1.pdf",
                    new ByteArrayResource("%PDF-704".getBytes(StandardCharsets.US_ASCII)), "application/pdf");
        }
        return message;
    }

    // ── Telegram ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Telegram: exact request (token in the path, no auth header); unknown fields are success")
    void should_sendMessage_when_telegramAccepts() {
        answer(TELEGRAM_SEND, 200, "{\"ok\":true,\"result\":{\"message_id\":1},\"added_later\":{}}");
        long chat = CHATS.incrementAndGet();

        assertThatCode(() -> telegram.send(chat, SMS_TEXT)).doesNotThrowAnyException();

        PROVIDERS.verify(1, postRequestedFor(urlEqualTo(TELEGRAM_SEND))
                .withHeader("Content-Type", equalTo(JSON_TYPE))
                .withoutHeader("Authorization")
                .withoutHeader("Accept")
                .withRequestBody(equalToJson("{\"chat_id\":" + chat + ",\"text\":\"Ваш код 704704\","
                        + "\"link_preview_options\":{\"is_disabled\":true}}")));
    }

    @ParameterizedTest
    @EnumSource(value = Bad.class, names = {"BROKEN_JSON", "HTML_PAGE"})
    @DisplayName("Telegram: a 200 with broken JSON or an HTML page is a transient delivery failure")
    void should_throwTransient_when_telegramAnswerIsBad(Bad bad) {
        answer(TELEGRAM_SEND, 200, bad);

        assertThatThrownBy(() -> telegram.send(CHATS.incrementAndGet(), SMS_TEXT))
                .isExactlyInstanceOf(TelegramDeliveryException.class)
                .hasMessage("Telegram sendMessage failed: HTTP 200 (no description)");
    }

    // ── Cloudflare ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("Cloudflare: exact request; a good answer with unknown fields counts as purged")
    void should_purge_when_cloudflareAccepts() {
        answer(PURGE, 200, "{\"success\":true,\"errors\":[],\"added_later\":1}");
        double purged = count("beautica.cdn_purge.purged.urls");

        purger.purgeUrls(List.of(MEDIA_URL));

        assertThat(count("beautica.cdn_purge.purged.urls") - purged).isEqualTo(1.0);
        PROVIDERS.verify(1, postRequestedFor(urlEqualTo(PURGE))
                .withHeader("Authorization", equalTo("Bearer cloudflare-704-token"))
                .withHeader("Content-Type", equalTo(JSON_TYPE))
                .withoutHeader("Accept")
                .withRequestBody(equalToJson("{\"files\":[\"" + MEDIA_URL + "\"]}")));
    }

    @ParameterizedTest
    @EnumSource(Bad.class)
    @DisplayName("Cloudflare: broken JSON, an HTML page or an empty 200 counts as failed, without a retry")
    void should_countFailure_when_cloudflareAnswerIsBad(Bad bad) {
        answer(PURGE, 200, bad);
        double failed = count("beautica.cdn_purge.failed.urls");

        assertThatCode(() -> purger.purgeUrls(List.of(MEDIA_URL))).doesNotThrowAnyException();

        assertThat(count("beautica.cdn_purge.failed.urls") - failed).isEqualTo(1.0);
        PROVIDERS.verify(1, postRequestedFor(urlEqualTo(PURGE)));
    }

    private double count(String metric) {
        return meterRegistry.counter(metric).count();
    }

    // ── Turnstile ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Turnstile: exactly the three form fields; a good answer with unknown fields passes")
    void should_verify_when_turnstileAccepts() {
        answer(SITEVERIFY, 200, "{\"success\":true,\"hostname\":\"beautica.app\",\"action\":\"otp_send\","
                + "\"added_later\":1}");

        assertThatCode(() -> turnstile.verify("widget-704", "203.0.113.7")).doesNotThrowAnyException();

        PROVIDERS.verify(1, postRequestedFor(urlEqualTo(SITEVERIFY))
                .withHeader("Content-Type", equalTo(FORM_TYPE))
                .withHeader("Accept", equalTo(JSON_TYPE))
                .withoutHeader("Authorization"));
        assertThat(sentForm(SITEVERIFY)).containsOnly(Map.entry("secret", "turnstile-test-aaaaaaaaaaaa"),
                Map.entry("response", "widget-704"), Map.entry("remoteip", "203.0.113.7"));
    }

    @ParameterizedTest
    @EnumSource(value = Bad.class, names = {"HTML_PAGE", "EMPTY_BODY"})
    @DisplayName("Turnstile: an HTML page or an empty 200 fails closed with 503")
    void should_failClosed_when_turnstileAnswerIsBad(Bad bad) {
        answer(SITEVERIFY, 200, bad);

        assertThatThrownBy(() -> turnstile.verify("widget-704", null))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(e.getMessage()).isEqualTo(ServiceUnavailableMessages.TURNSTILE_UNAVAILABLE);
                });
    }

    // ── Apple ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Apple code exchange: exact form; a good answer with unknown fields is read")
    void should_exchangeCode_when_appleAccepts() {
        answer(APPLE_TOKEN, 200, "{\"access_token\":\"a\",\"token_type\":\"Bearer\",\"expires_in\":3600,"
                + "\"refresh_token\":\"r-704\",\"id_token\":\"a.b.c\",\"added_later\":{}}");

        AppleAuthClient.TokenResponse response = apple.exchangeCode("app.beautica.704", "code-704");

        assertThat(response.idToken()).isEqualTo("a.b.c");
        assertThat(response.refreshToken()).isEqualTo("r-704");
        verifyAppleForm(APPLE_TOKEN);
        assertThat(sentForm(APPLE_TOKEN)).containsOnly(Map.entry("client_id", "app.beautica.704"),
                Map.entry("client_secret", "apple-704-client-secret"), Map.entry("code", "code-704"),
                Map.entry("grant_type", "authorization_code"));
    }

    @Test
    @DisplayName("Apple revoke: exact form")
    void should_postRevokeForm_when_appleRevokes() {
        answer(APPLE_REVOKE, 200, "");

        assertThatCode(() -> apple.revoke("app.beautica.704", "r-704")).doesNotThrowAnyException();

        verifyAppleForm(APPLE_REVOKE);
        assertThat(sentForm(APPLE_REVOKE)).containsOnly(Map.entry("client_id", "app.beautica.704"),
                Map.entry("client_secret", "apple-704-client-secret"), Map.entry("token", "r-704"),
                Map.entry("token_type_hint", "refresh_token"));
    }

    @ParameterizedTest
    @EnumSource(Bad.class)
    @DisplayName("Apple code exchange: broken JSON, an HTML page or an empty body is «unreadable_response»")
    void should_failExchange_when_appleAnswerIsBad(Bad bad) {
        answer(APPLE_TOKEN, 200, bad);

        assertThatThrownBy(() -> apple.exchangeCode("app.beautica.704", "code-704"))
                .isInstanceOfSatisfying(AppleCallException.class,
                        e -> assertThat(e.reason()).isEqualTo(ExternalCallFailure.UNREADABLE_RESPONSE));
    }

    @ParameterizedTest
    @EnumSource(Bad.class)
    @DisplayName("Apple revoke: any 2xx is success, whatever the body")
    void should_succeedRevoke_when_appleAnswerIsBad(Bad bad) {
        answer(APPLE_REVOKE, 200, bad);

        assertThatCode(() -> apple.revoke("app.beautica.704", "r-704")).doesNotThrowAnyException();
    }

    private void verifyAppleForm(String path) {
        PROVIDERS.verify(1, postRequestedFor(urlEqualTo(path))
                .withHeader("Content-Type", equalTo(FORM_TYPE))
                .withoutHeader("Accept")
                .withoutHeader("Authorization"));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static WireMockServer started() {
        WireMockServer server = new WireMockServer(options().dynamicPort());
        server.start();
        server.stubFor(any(anyUrl()).atPriority(10).willReturn(aResponse().withStatus(404)));
        return server;
    }

    private static String url(String path) {
        return PROVIDERS.baseUrl() + path;
    }

    private static void answer(String path, int status, String body) {
        answer(path, status, JSON_TYPE, body);
    }

    private static void answer(String path, int status, Bad bad) {
        answer(path, status, bad.contentType, bad.body);
    }

    private static void answer(String path, int status, String contentType, String body) {
        PROVIDERS.stubFor(post(urlEqualTo(path)).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", contentType).withBody(body)));
    }

    private static Map<String, String> sentForm(String path) {
        String body = PROVIDERS.findAll(postRequestedFor(urlEqualTo(path))).get(0).getBodyAsString();
        Map<String, String> form = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            String[] parts = pair.split("=", 2);
            form.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return form;
    }
}
