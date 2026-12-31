package com.beautica.notification.service;

import com.beautica.booking.repository.BookingRepository;
import com.beautica.notification.crypto.OutboxPayloadCipher;
import com.beautica.notification.entity.NotificationOutboxEntry;
import com.beautica.notification.entity.OutboxEventType;
import com.beautica.notification.entity.OutboxStatus;
import com.beautica.notification.inapp.push.InAppPushDispatcher;
import com.beautica.notification.repository.NotificationOutboxRepository;
import tools.jackson.databind.ObjectMapper;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;
import org.thymeleaf.context.IContext;
import org.thymeleaf.spring6.SpringTemplateEngine;

import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * Real {@link NotificationOutboxDrainWorker} + real {@link NotificationService} + real
 * {@link EmailNotificationService}, with only the {@link JavaMailSender} faked. Proves an SMTP
 * failure is no longer recorded as {@code SENT} (the original swallow bug).
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Outbox drain - SMTP failure end to end (unit)")
class NotificationOutboxEmailFailureTest {

    private static final ObjectMapper MAPPER = tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();
    private static final String RECIPIENT = "fail-recipient@example.com";
    private static final UUID REQUESTER_ID = UUID.fromString("00000000-0000-0000-0000-000000000491");

    @Mock private NotificationOutboxRepository outboxRepository;
    @Mock private BookingRepository bookingRepository;
    @Mock private BookingVisitResolver visitResolver;
    @Mock private OutboxPayloadCipher cipher;
    @Mock private InAppPushDispatcher inAppPushDispatcher;
    @Mock private JavaMailSender mailSender;
    @Mock private SpringTemplateEngine templateEngine;
    @Mock private RequestDecisionLoader requestDecisionLoader;
    @Mock private RequestDecisionLoader.Snapshot decisions;
    @Mock private com.beautica.user.User requester;

    private NotificationOutboxDrainWorker worker;
    private final com.beautica.user.UserRepository users =
            org.mockito.Mockito.mock(com.beautica.user.UserRepository.class);

    @BeforeEach
    void setUp() {
        EmailNotificationService email = new EmailNotificationService(mailSender, templateEngine, "noreply@beautica.app");
        NotificationService notification = new NotificationService(email, null, null, null, null, null, "https://beautica.app");
        worker = new NotificationOutboxDrainWorker(
                outboxRepository, notification, bookingRepository, visitResolver, MAPPER, cipher, inAppPushDispatcher,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), requestDecisionLoader,
                new com.beautica.user.security.TelegramLinkedMailer(users, email,
                        new com.beautica.config.TelegramAccountProperties(java.util.Set.of(), false)),
                org.mockito.Mockito.mock(com.beautica.notification.telegram.account.TelegramAccountDispatcher.class));
        ReflectionTestUtils.setField(worker, "self", worker);

        lenient().when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        // B520: the invite is an SMS now — the requester's decision e-mail (REQUEST_DECIDED) is the e-mail row here.
        lenient().when(requestDecisionLoader.load(any())).thenReturn(decisions);
        lenient().when(decisions.target(any())).thenReturn(new RequestDecisionTarget("Манікюр", null, REQUESTER_ID));
        lenient().when(decisions.recipient(any())).thenReturn(requester);
        lenient().when(requester.getEmail()).thenReturn(RECIPIENT);
        lenient().when(requester.isActive()).thenReturn(true);
        lenient().when(mailSender.createMimeMessage())
                .thenAnswer(inv -> new MimeMessage(Session.getInstance(new Properties())));
        lenient().when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>x</html>");
    }

    private NotificationOutboxEntry emailEntry(int attempts) throws Exception {
        NotificationOutboxEntry e = new NotificationOutboxEntry();
        e.setEventType(OutboxEventType.REQUEST_DECIDED);
        e.setAttempts(attempts);
        e.setStatus(OutboxStatus.PENDING);
        e.setAggregateId(REQUESTER_ID);
        e.setPayload(MAPPER.writeValueAsString(Map.of(
                NotificationOutboxService.REQUEST_KIND, RequestKind.CATEGORY_REQUEST.name(),
                NotificationOutboxService.REQUEST_ID, "1",
                NotificationOutboxService.REQUEST_APPROVED, "true",
                NotificationOutboxService.RECIPIENT_USER_ID, REQUESTER_ID.toString())));
        return e;
    }

    private NotificationOutboxEntry drain(NotificationOutboxEntry entry) {
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(entry));
        worker.drain();
        return entry;
    }

    @Test
    @DisplayName("SMTP throws MailException — row is retried (PENDING, attempt +1), never SENT")
    void should_markRetry_when_smtpThrowsMailException() throws Exception {
        doThrow(new MailSendException("550 rejected " + RECIPIENT)).when(mailSender).send(any(MimeMessage.class));

        NotificationOutboxEntry entry = drain(emailEntry(0));

        assertThat(entry.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(entry.getAttempts()).isEqualTo(1);
        assertThat(entry.getLastError()).isNotNull().doesNotContain(RECIPIENT);
    }

    @Test
    @DisplayName("SMTP keeps failing up to MAX_ATTEMPTS — row is dead-lettered")
    void should_markDead_when_smtpKeepsFailingUntilMaxAttempts() throws Exception {
        doThrow(new MailSendException("SMTP down")).when(mailSender).send(any(MimeMessage.class));

        NotificationOutboxEntry entry = drain(emailEntry(NotificationOutboxDrainWorker.MAX_ATTEMPTS - 1));

        assertThat(entry.getStatus()).isEqualTo(OutboxStatus.DEAD);
        assertThat(entry.getAttempts()).isEqualTo(NotificationOutboxDrainWorker.MAX_ATTEMPTS);
    }

    @Test
    @DisplayName("SMTP accepts the message — row is SENT")
    void should_markSent_when_smtpSucceeds() throws Exception {
        doNothing().when(mailSender).send(any(MimeMessage.class));

        NotificationOutboxEntry entry = drain(emailEntry(0));

        assertThat(entry.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(entry.getLastError()).isNull();
    }

    @Test
    @DisplayName("phase 772: the Telegram notice e-mail fails on the first drain (PENDING) and arrives on the second")
    void should_retryTelegramNotice_when_firstSmtpSendFails() throws Exception {
        when(users.findConfirmedEmailById(REQUESTER_ID)).thenReturn(java.util.Optional.of(RECIPIENT));
        NotificationOutboxEntry entry = new NotificationOutboxEntry();
        entry.setEventType(OutboxEventType.TELEGRAM_LINKED_EMAIL);
        entry.setStatus(OutboxStatus.PENDING);
        entry.setAggregateId(REQUESTER_ID);
        doThrow(new MailSendException("451 try later")).doNothing().when(mailSender).send(any(MimeMessage.class));

        drain(entry);
        assertThat(entry.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(entry.getAttempts()).isEqualTo(1);
        drain(entry);

        assertThat(entry.getStatus()).isEqualTo(OutboxStatus.SENT);
        var context = org.mockito.ArgumentCaptor.forClass(IContext.class);
        org.mockito.Mockito.verify(templateEngine, org.mockito.Mockito.atLeastOnce())
                .process(org.mockito.ArgumentMatchers.eq("email/contact-changed"), context.capture());
        assertThat(context.getValue().getVariable("telegramLinked")).isEqualTo(true);
        var sent = org.mockito.ArgumentCaptor.forClass(MimeMessage.class);
        org.mockito.Mockito.verify(mailSender, org.mockito.Mockito.times(2)).send(sent.capture());
        assertThat(sent.getValue().getSubject()).isEqualTo(
                com.beautica.notification.inapp.push.SecurityNoticeExpectedCopy.EMAIL_SUBJECT_TELEGRAM_LINKED);
    }
}
