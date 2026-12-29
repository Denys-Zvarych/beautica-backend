package com.beautica.notification;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.Role;
import com.beautica.booking.entity.Booking;
import com.beautica.notification.service.BookingVisit;
import com.beautica.master.entity.Master;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.user.User;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.beautica.notification.mail.BrevoApiMailSender;
import com.beautica.notification.mail.MailTransportProperties;
import com.beautica.notification.service.EmailNotificationService;
import com.beautica.notification.service.NotificationOutboxDrainWorker;
import com.beautica.notification.service.NotificationOutboxService;
import com.beautica.notification.service.RequestDecisionEvent;
import com.beautica.notification.service.RequestDecisionLoader;
import com.beautica.notification.service.RequestDecisionTarget;
import com.beautica.notification.service.RequestKind;
import com.beautica.support.dto.SupportAttachment;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.thymeleaf.spring6.SpringTemplateEngine;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Phase 374 — the outbox over the Brevo HTTPS API transport, end to end on real Postgres: the context runs with
 * {@code app.mail.transport=brevo-api}, so the ONLY {@link JavaMailSender} is {@link BrevoApiMailSender}, pointed at
 * WireMock. Real outbox, real drain worker, real Thymeleaf; the base class's {@code @MockitoBean EmailNotificationService}
 * delegates {@code sendRequestDecisionEmail} (B520: was the invite e-mail) to a real instance built on the context's sender and mail properties.
 */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
        "app.mail.transport=brevo-api",
        "app.mail.logo-url=https://beautica.app/email/logo.png",
        "app.mail.brevo-api.api-key=xkeysib-it-secret-key"
})
@DisplayName("Phase 374 — outbox over the Brevo HTTPS API transport (WireMock + Testcontainers)")
class BrevoApiOutboxIT extends AbstractIntegrationTest {

    private static final String PATH = "/v3/smtp/email";
    private static final String DEAD_METRIC = "notification.outbox.dead";
    private static final String BREAKER_METRIC = "notification.outbox.breaker.trips";
    private static final WireMockServer BREVO = new WireMockServer(options().dynamicPort());

    static {
        // JVM-lifetime like the Postgres container: the base URL must exist before the context is cached.
        BREVO.start();
    }

    @DynamicPropertySource
    static void brevoBaseUrl(DynamicPropertyRegistry registry) {
        registry.add("app.mail.brevo-api.base-url", BREVO::baseUrl);
    }

    @Autowired
    private JavaMailSender mailSender;
    @Autowired
    private MailTransportProperties mailProperties;
    @Autowired
    private SpringTemplateEngine templateEngine;
    @Autowired
    private NotificationOutboxDrainWorker drainWorker;
    @Autowired
    private NotificationOutboxService outboxService;
    @Autowired
    private PlatformTransactionManager txManager;
    @Autowired
    private MeterRegistry meterRegistry;

    private static final ObjectMapper JSON = tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();
    private static final String LOGO_URL = "https://beautica.app/email/logo.png";

    @BeforeEach
    void wireRealEmailServiceOnTheApiTransport() {
        BREVO.resetAll();
        EmailNotificationService realEmail =
                new EmailNotificationService(mailSender, templateEngine, "noreply@beautica.app", mailProperties);
        doAnswer(inv -> {
            realEmail.sendRequestDecisionEmail(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2),
                    inv.getArgument(3), inv.getArgument(4));
            return null;
        }).when(emailNotificationService).sendRequestDecisionEmail(anyString(), any(), anyBoolean(), anyString(), any());
        // B520: the invite is an SMS now — the requester's decision e-mail (REQUEST_DECIDED) is this test's e-mail row.
        // The loader is mocked so no category-request fixture is needed: every row resolves to its seeded address.
        recipients.clear();
        when(requestDecisionLoader.load(any())).thenAnswer(inv -> snapshotFor(inv.getArgument(0)));
    }

    private static void stub(int status, String body) {
        BREVO.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    private UUID enqueueEmail(String email, int minutesAgo) {
        UUID aggregateId = UUID.randomUUID();
        recipients.put(aggregateId, email);
        new TransactionTemplate(txManager).executeWithoutResult(status -> outboxService.enqueueRequestDecided(
                RequestKind.CATEGORY_REQUEST, "1", true, aggregateId));
        jdbcTemplate.update("UPDATE notification_outbox SET created_at = now() - make_interval(mins => ?) "
                + "WHERE aggregate_id = ?", minutesAgo, aggregateId);
        return aggregateId;
    }

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private RequestDecisionLoader requestDecisionLoader;

    /** Recipient user id (= aggregate id) → address, per test. */
    private final Map<UUID, String> recipients = new java.util.concurrent.ConcurrentHashMap<>();

    private RequestDecisionLoader.Snapshot snapshotFor(java.util.Collection<RequestDecisionEvent> events) {
        Map<UUID, com.beautica.user.User> users = new java.util.HashMap<>();
        for (RequestDecisionEvent event : events) {
            com.beautica.user.User user = mock(com.beautica.user.User.class);
            when(user.getEmail()).thenReturn(recipients.get(event.recipientUserId()));
            when(user.isActive()).thenReturn(true);
            users.put(event.recipientUserId(), user);
        }
        RequestDecisionLoader.Snapshot snapshot = mock(RequestDecisionLoader.Snapshot.class);
        when(snapshot.target(any())).thenAnswer(inv -> new RequestDecisionTarget("Манікюр", null,
                ((RequestDecisionEvent) inv.getArgument(0)).recipientUserId()));
        when(snapshot.recipient(any())).thenAnswer(inv ->
                users.get(((RequestDecisionEvent) inv.getArgument(0)).recipientUserId()));
        return snapshot;
    }

    private Map<String, Object> row(UUID aggregateId) {
        return jdbcTemplate.queryForMap(
                "SELECT status, attempts, last_error FROM notification_outbox WHERE aggregate_id = ?", aggregateId);
    }

    private double counter(String name) {
        return meterRegistry.counter(name).count();
    }

    @Test
    @DisplayName("the context's only JavaMailSender is the API sender — no SMTP JavaMailSenderImpl exists")
    void should_wireBrevoApiSender_when_transportBrevoApi() {
        assertThat(mailSender).isInstanceOf(BrevoApiMailSender.class);
    }

    @Test
    @DisplayName("201 — an invite row drains to SENT; the API got htmlContent with the hosted logo; no recipient in logs")
    void should_sendRowOverApi_when_brevoAccepts(CapturedOutput output) {
        stub(201, "{\"messageId\":\"<it@smtp-relay.mailin.fr>\"}");
        UUID invite = enqueueEmail("invitee-zq374@beautica.test", 1);

        drainWorker.drain();

        assertThat(row(invite).get("status")).isEqualTo("SENT");
        List<ServeEvent> events = BREVO.getAllServeEvents();
        assertThat(events).singleElement().satisfies(e -> {
            String body = e.getRequest().getBodyAsString();
            assertThat(e.getRequest().getHeader("api-key")).isEqualTo("xkeysib-it-secret-key");
            assertThat(body).contains("\"htmlContent\"").contains("https://beautica.app/email/logo.png")
                    .doesNotContain("cid:beauticaLogo").doesNotContain("\"attachment\"");
        });
        assertThat(output.getAll()).doesNotContain("invitee-zq374").doesNotContain("xkeysib-it-secret-key");
    }

    @Test
    @DisplayName("Phase 704 (D4) — 201 with broken JSON: the row is SENT after one drain and never sent again")
    void should_sendRowOnce_when_brevoAcceptedAnswerIsBrokenJson() {
        stub(201, "{\"messageId\":\"<it@smtp");
        UUID row = enqueueEmail("broken-zq704@beautica.test", 1);

        drainWorker.drain();

        assertThat(row(row).get("status")).isEqualTo("SENT");

        drainWorker.drain();

        BREVO.verify(1, postRequestedFor(urlEqualTo(PATH)));
    }

    @Test
    @DisplayName("503 ×3 — the breaker trips once, the 4th (youngest) row stays PENDING with attempts unchanged")
    void should_tripBreaker_when_brevoReturns503() {
        stub(503, "{\"code\":\"x\",\"message\":\"down\"}");
        UUID first = enqueueEmail("a-zq374@beautica.test", 40);
        UUID second = enqueueEmail("b-zq374@beautica.test", 30);
        UUID third = enqueueEmail("c-zq374@beautica.test", 20);
        UUID youngest = enqueueEmail("d-zq374@beautica.test", 10);
        double tripsBefore = counter(BREAKER_METRIC);

        drainWorker.drain();

        for (UUID failed : List.of(first, second, third)) {
            assertThat(row(failed).get("status")).isEqualTo("PENDING");
            assertThat(row(failed).get("attempts")).isEqualTo(1);
        }
        assertThat(row(youngest).get("attempts")).as("breaker deferral is not an attempt").isEqualTo(0);
        assertThat(row(youngest).get("status")).isEqualTo("PENDING");
        assertThat(counter(BREAKER_METRIC) - tripsBefore).isEqualTo(1.0);
        BREVO.verify(3, postRequestedFor(urlEqualTo(PATH)));
    }

    @Test
    @DisplayName("400 invalid_parameter — not counted by the breaker (all 4 rows attempted); DEAD after 3 attempts")
    void should_notTripBreakerAndDeadLetter_when_brevoReturns400InvalidParameter() {
        stub(400, "{\"code\":\"invalid_parameter\",\"message\":\"bad a-zq374@beautica.test\"}");
        List<UUID> rows = List.of(enqueueEmail("a-zq374@beautica.test", 40), enqueueEmail("b-zq374@beautica.test", 30),
                enqueueEmail("c-zq374@beautica.test", 20), enqueueEmail("d-zq374@beautica.test", 10));
        double tripsBefore = counter(BREAKER_METRIC);
        double deadBefore = counter(DEAD_METRIC);

        drainWorker.drain();

        assertThat(rows).allSatisfy(r -> assertThat(row(r).get("attempts")).isEqualTo(1));
        assertThat(counter(BREAKER_METRIC) - tripsBefore).as("permanent failures never trip the breaker").isZero();
        assertThat((String) row(rows.get(0)).get("last_error")).doesNotContain("a-zq374").doesNotContain("bad");

        drainWorker.drain();
        drainWorker.drain();

        assertThat(rows).allSatisfy(r -> assertThat(row(r).get("status")).isEqualTo("DEAD"));
        assertThat(counter(DEAD_METRIC) - deadBefore).isEqualTo(4.0);
    }

    @Test
    @DisplayName("phase 441: Brevo 503 on an outbox row — exactly one ERROR (brevo-api, at the call); the drain worker re-maps at WARN")
    void should_logOneErrorOnly_when_outboxDrainHitsBrevo503() {
        stub(503, "{\"code\":\"x\",\"message\":\"down\"}");
        UUID row = enqueueEmail("one-zq441@beautica.test", 5);
        ch.qos.logback.classic.Logger root = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        root.addAppender(appender);

        try {
            drainWorker.drain();
        } finally {
            root.detachAppender(appender);
            appender.stop();
        }

        assertThat(row(row).get("attempts")).isEqualTo(1);
        assertThat(appender.list)
                .filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR)
                .filteredOn(e -> !e.getLoggerName().startsWith("com.beautica.support"))
                .as("one failed call = one ERROR; outbox / EmailNotificationService only re-map")
                .singleElement()
                .satisfies(e -> assertThat(e.getFormattedMessage())
                        .startsWith("External call failed service=brevo-api op=send http=503 "));
        assertThat(appender.list).anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                && e.getFormattedMessage().startsWith("Outbox dispatch failed"));
    }

    @Test
    @DisplayName("support contact — attachment and reply-to go out in a single API request")
    void should_sendSupportContactInOneRequest_when_attachmentAndReplyTo() throws Exception {
        stub(201, "{\"messageId\":\"m\"}");
        EmailService realEmailService = new EmailService(mailSender, templateEngine, "noreply@beautica.app");
        byte[] pdf = "%PDF-1.4 support".getBytes();

        realEmailService.sendSupportContactEmail("support@beautica.app", UUID.randomUUID().toString(),
                "user-zq374@example.com", "Help", "body text",
                List.of(new SupportAttachment("attachment-1.pdf", "application/pdf", pdf))).get();

        assertThat(BREVO.getAllServeEvents()).singleElement().satisfies(e -> {
            String body = e.getRequest().getBodyAsString();
            assertThat(body).contains("\"replyTo\":{\"email\":\"user-zq374@example.com\"}")
                    .contains("\"name\":\"attachment-1.pdf\"")
                    .contains(Base64.getEncoder().encodeToString(pdf));
        });
    }

    @Test
    @DisplayName("401 unauthorized ×3 — a revoked/IP-blocked key trips the breaker; rows stay PENDING, none DEAD (D5)")
    void should_tripBreakerWithoutDeadLetter_when_brevoRejectsTheKey() {
        stub(401, "{\"code\":\"unauthorized\",\"message\":\"Key not found\"}");
        List<UUID> attempted = List.of(enqueueEmail("a-zq374@beautica.test", 40),
                enqueueEmail("b-zq374@beautica.test", 30), enqueueEmail("c-zq374@beautica.test", 20));
        UUID youngest = enqueueEmail("d-zq374@beautica.test", 10);
        double tripsBefore = counter(BREAKER_METRIC);
        double deadBefore = counter(DEAD_METRIC);

        drainWorker.drain();

        assertThat(attempted).allSatisfy(r -> {
            assertThat(row(r).get("status")).isEqualTo("PENDING");
            assertThat(row(r).get("attempts")).isEqualTo(1);
            assertThat((String) row(r).get("last_error")).as("Brevo message never persisted")
                    .doesNotContain("Key not found").doesNotContain("zq374");
        });
        assertThat(row(youngest).get("attempts")).as("breaker deferral is not an attempt").isEqualTo(0);
        assertThat(counter(BREAKER_METRIC) - tripsBefore).as("auth failure is a system outage").isEqualTo(1.0);
        assertThat(counter(DEAD_METRIC) - deadBefore).as("a bad key must not mass-DEAD the outbox").isZero();
        BREVO.verify(3, postRequestedFor(urlEqualTo(PATH)));
    }

    static Stream<Arguments> logoBearingMails() {
        return Stream.of(
                Arguments.of("password-reset OTP", "Код для скидання паролю Beautica",
                        (Consumer<EmailNotificationService>) s -> s.sendPasswordResetOtpEmail(
                                new User("otp-zq374@beautica.test", "hash", Role.CLIENT, "Olena", "Test", null),
                                "374905")),
                Arguments.of("email verification OTP", "Код підтвердження Beautica",
                        (Consumer<EmailNotificationService>) s -> s.sendVerificationEmail(
                                "otp-zq374@beautica.test", "374905")),
                Arguments.of("new booking (provider)", "Нове бронювання",
                        (Consumer<EmailNotificationService>) s -> s.sendNewBookingEmail(
                                "otp-zq374@beautica.test", BookingVisit.single(booking()))),
                Arguments.of("booking confirmed (client)", "Бронювання підтверджено",
                        (Consumer<EmailNotificationService>) s -> s.sendBookingConfirmedEmail(
                                "otp-zq374@beautica.test", BookingVisit.single(booking()))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("logoBearingMails")
    @DisplayName("AC2 — OTP and booking mails go out as ONE API request: sender noreply@beautica.app/Beautica, "
            + "hosted logo in htmlContent, no CID part, no recipient or OTP in logs")
    void should_sendLogoBearingMailOverApi_when_hostedLogoConfigured(
            String label, String subject, Consumer<EmailNotificationService> sendCall, CapturedOutput output)
            throws Exception {
        stub(201, "{\"messageId\":\"m\"}");
        EmailNotificationService realEmail =
                new EmailNotificationService(mailSender, templateEngine, "noreply@beautica.app", mailProperties);

        sendCall.accept(realEmail);

        assertThat(BREVO.getAllServeEvents()).as("%s: a CID part would be rejected before any request", label)
                .singleElement().satisfies(e -> {
                    JsonNode json = JSON.readTree(e.getRequest().getBodyAsString());
                    assertThat(json.at("/sender/email").asText()).isEqualTo("noreply@beautica.app");
                    assertThat(json.at("/sender/name").asText()).isEqualTo("Beautica");
                    assertThat(json.at("/to/0/email").asText()).isEqualTo("otp-zq374@beautica.test");
                    assertThat(json.get("to")).hasSize(1);
                    assertThat(json.has("replyTo")).as("no reply-to outside support contact").isFalse();
                    assertThat(json.at("/subject").asText()).isEqualTo(subject);
                    assertThat(json.has("attachment")).isFalse();
                    assertThat(json.at("/htmlContent").asText())
                            .contains("src=\"" + LOGO_URL + "\"").doesNotContain("cid:");
                });
        assertThat(output.getAll()).doesNotContain("otp-zq374").doesNotContain("374905")
                .doesNotContain("xkeysib-it-secret-key");
    }

    /** Minimal booking graph for the visit templates; a real {@link Master} so the display-name branch runs. */
    @Test
    @DisplayName("Phase 496 — a CONFIRMED booking's .ics travels the Brevo API as one base64 attachment "
            + "named beautica-booking.ics whose bytes are the METHOD:REQUEST calendar")
    void should_sendIcsAsBase64Attachment_when_confirmedEmailOverApi() throws Exception {
        // Arrange
        stub(201, "{\"messageId\":\"m\"}");
        Booking booking = booking();
        UUID bookingId = UUID.randomUUID();
        when(booking.getId()).thenReturn(bookingId);
        when(booking.getStatus()).thenReturn(com.beautica.booking.enums.BookingStatus.CONFIRMED);
        when(booking.getEndsAt()).thenReturn(OffsetDateTime.of(2026, 11, 3, 11, 0, 0, 0, ZoneOffset.UTC));
        when(booking.getClient().getEmail()).thenReturn("otp-zq374@beautica.test");
        EmailNotificationService realEmail =
                new EmailNotificationService(mailSender, templateEngine, "noreply@beautica.app", mailProperties);

        // Act
        realEmail.sendBookingConfirmedEmail("otp-zq374@beautica.test", BookingVisit.single(booking));

        // Assert
        assertThat(BREVO.getAllServeEvents()).singleElement().satisfies(e -> {
            JsonNode json = JSON.readTree(e.getRequest().getBodyAsString());
            assertThat(json.get("attachment")).hasSize(1);
            assertThat(json.at("/attachment/0/name").asText()).isEqualTo(BookingIcsExpectedContent.FILE_NAME);
            String ics = new String(Base64.getDecoder().decode(json.at("/attachment/0/content").asText()),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertThat(BookingIcsExpectedContent.lines(ics)).contains(BookingIcsExpectedContent.METHOD_REQUEST,
                    BookingIcsExpectedContent.uidLine(bookingId));
        });
    }

    private static Booking booking() {
        User client = mock(User.class);
        when(client.getFirstName()).thenReturn("Olena");
        when(client.getLastName()).thenReturn("Client");
        User masterUser = mock(User.class);
        when(masterUser.getFirstName()).thenReturn("Iryna");
        when(masterUser.getLastName()).thenReturn("Master");
        ServiceDefinition definition = mock(ServiceDefinition.class);
        when(definition.getName()).thenReturn("Манікюр");
        MasterServiceAssignment assignment = mock(MasterServiceAssignment.class);
        when(assignment.getServiceDefinition()).thenReturn(definition);
        Booking booking = mock(Booking.class);
        when(booking.getClient()).thenReturn(client);
        when(booking.getMaster()).thenReturn(Master.builder().user(masterUser).build());
        when(booking.getMasterService()).thenReturn(assignment);
        when(booking.getStartsAt()).thenReturn(OffsetDateTime.of(2026, 11, 3, 10, 0, 0, 0, ZoneOffset.UTC));
        // price_at_booking is NOT NULL (V18): a real row always carries the snapshot ServiceLines renders
        when(booking.getPriceAtBooking()).thenReturn(new java.math.BigDecimal("500.00"));
        when(booking.getDurationMinutesAtBooking()).thenReturn(60);
        return booking;
    }
}
