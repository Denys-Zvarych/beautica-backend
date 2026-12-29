package com.beautica.notification.service;

import com.beautica.auth.Role;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.enums.BookingStatus;
import com.beautica.master.entity.Master;
import com.beautica.notification.BookingIcsExpectedContent;
import com.beautica.notification.BookingReminderEmailExpectedCopy;
import com.beautica.notification.EmailContentExpectedCopy;
import com.beautica.notification.RequestDecisionEmailExpectedCopy;
import com.beautica.notification.ServiceLineExpectedCopy;
import com.beautica.notification.email.ServiceLine;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.user.User;
import jakarta.mail.BodyPart;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.util.ArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.thymeleaf.context.Context;
import org.thymeleaf.context.IContext;
import org.thymeleaf.spring6.SpringTemplateEngine;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("EmailNotificationService — unit")
class EmailNotificationServiceTest {

    private static final int DEFAULT_DURATION_MINUTES = 60;
    private static final String FROM_ADDRESS = "noreply@beautica.app";

    @Mock
    private JavaMailSender mailSender;

    @Mock
    private SpringTemplateEngine templateEngine;

    private EmailNotificationService service;

    @BeforeEach
    void setUp() {
        // Explicit construction — fromAddress is a constructor @Value param, not @InjectMocks territory.
        service = new EmailNotificationService(mailSender, templateEngine, FROM_ADDRESS);
    }

    // -------------------------------------------------------------------------
    // sendNewBookingEmail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Sends new-booking notification email to master via mailSender with the email/new-booking template")
    void should_callMailSenderSend_when_sendNewBookingEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>new-booking</html>");
        Booking booking = buildBookingMock(
                "Тест", "Клієнт",
                "Майстер", "Іванов",
                "Тест послуга",
                OffsetDateTime.of(2025, 6, 15, 10, 0, 0, 0, ZoneOffset.UTC)
        );
        ArgumentCaptor<String> templateCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendNewBookingEmail("client@example.com", BookingVisit.single(booking));

        verify(templateEngine).process(templateCaptor.capture(), contextCaptor.capture());
        verify(mailSender).send(realMessage);

        assertThat(templateCaptor.getValue()).isEqualTo("email/new-booking");
        assertThat(realMessage.getSubject()).isEqualTo("Нове бронювання");

        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("clientName")).isEqualTo("Тест Клієнт");
        assertThat(captured.getVariable("masterName")).isEqualTo("Майстер Іванов");
        // A single-service booking must still produce the exact one-service shape the template
        // rendered before visits existed: a one-element list, the singular label, and NO duration
        // row (visitHeader null suppresses it) — that is what keeps the render byte-identical.
        assertThat(captured.getVariable("serviceLabel")).isEqualTo("Послуга");
        assertThat(captured.getVariable("visitHeader")).isNull();
        assertThat(lineTexts(captured)).containsExactly(
                ServiceLineExpectedCopy.text("13:00", "Тест послуга", "1 год", "500 ₴"));
    }

    @Test
    @DisplayName("should format startsAt in Kyiv timezone when sendNewBookingEmail is called")
    void should_formatStartsAtInKyivTimezone_when_sendNewBookingEmailCalled() throws Exception {
        // UTC 10:00 = Kyiv (UTC+3) 13:00 on same date
        OffsetDateTime utcTime = OffsetDateTime.of(2025, 6, 15, 10, 0, 0, 0, ZoneOffset.UTC);
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>booking</html>");
        Booking booking = buildBookingMock("Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга", utcTime);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendNewBookingEmail("client@example.com", BookingVisit.single(booking));

        verify(templateEngine).process(anyString(), contextCaptor.capture());

        Context captured = (Context) contextCaptor.getValue();
        assertThat((String) captured.getVariable("startsAt")).isEqualTo("13:00, 15 червня 2025");
    }

    @Test
    @DisplayName("should format startsAt as UTC+2 when sendNewBookingEmail is called with a winter date")
    void should_formatStartsAtAsKyivWinter_when_sendNewBookingEmailCalled() throws Exception {
        // UTC 10:00 in November = Kyiv (UTC+2, winter) 12:00
        OffsetDateTime utcTime = OffsetDateTime.of(2025, 11, 15, 10, 0, 0, 0, ZoneOffset.UTC);
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>booking</html>");
        Booking booking = buildBookingMock("Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга", utcTime);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendNewBookingEmail("client@example.com", BookingVisit.single(booking));

        verify(templateEngine).process(anyString(), contextCaptor.capture());
        assertThat((String) ((Context) contextCaptor.getValue()).getVariable("startsAt"))
                .isEqualTo("12:00, 15 листопада 2025");
    }

    @Test
    @DisplayName("sendNewBookingEmail passes EVERY service of a multi-service visit into the template "
            + "context, with the plural label and the visit-level duration")
    void should_passEveryServiceAndVisitTotals_when_sendNewBookingEmailCalledForVisit() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>visit</html>");
        // 10:00 UTC = 13:00 Kyiv (summer). 60 + 90 minutes of service time, last item ends 13:00 UTC.
        OffsetDateTime start = OffsetDateTime.of(2025, 6, 15, 10, 0, 0, 0, ZoneOffset.UTC);
        Booking lead = buildBookingMock("Тест", "Клієнт", "Майстер", "Іванов", "Стрижка", start);
        lenient().when(lead.getEndsAt()).thenReturn(start.plusMinutes(60));
        lenient().when(lead.getDurationMinutesAtBooking()).thenReturn(60);
        Booking second = buildVisitItemMock("Фарбування", start.plusMinutes(60), 90);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendNewBookingEmail("master@example.com", BookingVisit.of(lead, List.of(lead, second)));

        verify(templateEngine).process(anyString(), contextCaptor.capture());
        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("serviceLabel")).isEqualTo("Послуги");
        assertThat((String) captured.getVariable("startsAt")).isEqualTo("13:00, 15 червня 2025");
        assertThat((String) captured.getVariable("visitHeader"))
                .as("60+90 min; first item 13:00 Kyiv, last item ends 12:30 UTC = 15:30 Kyiv")
                .isEqualTo(ServiceLineExpectedCopy.visitHeader("нд, 15 червня", "13:00", "15:30"));
        assertThat(lineTexts(captured)).containsExactly(
                ServiceLineExpectedCopy.text("13:00", "Стрижка", "1 год", "500 ₴"),
                ServiceLineExpectedCopy.text("14:00", "Фарбування", "1 год 30 хв", "500 ₴"));
    }

    @Test
    @DisplayName("sendBookingConfirmedEmail passes EVERY service of a multi-service visit into the "
            + "client-facing template context")
    void should_passEveryService_when_sendBookingConfirmedEmailCalledForVisit() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>visit</html>");
        OffsetDateTime start = OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC);
        Booking lead = buildBookingMock("Тест", "Клієнт", "Майстер", "Іванов", "Манікюр", start);
        lenient().when(lead.getEndsAt()).thenReturn(start.plusMinutes(45));
        lenient().when(lead.getDurationMinutesAtBooking()).thenReturn(45);
        Booking second = buildVisitItemMock("Педикюр", start.plusMinutes(45), 45);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendBookingConfirmedEmail("client@example.com", BookingVisit.of(lead, List.of(lead, second)));

        verify(templateEngine).process(anyString(), contextCaptor.capture());
        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("serviceLabel")).isEqualTo("Послуги");
        assertThat((String) captured.getVariable("visitHeader"))
                .isEqualTo(ServiceLineExpectedCopy.visitHeader("вт, 1 липня", "12:00", "13:30"));
        assertThat(lineTexts(captured)).containsExactly(
                ServiceLineExpectedCopy.text("12:00", "Манікюр", "45 хв", "500 ₴"),
                ServiceLineExpectedCopy.text("12:45", "Педикюр", "45 хв", "500 ₴"));
    }

    // -------------------------------------------------------------------------
    // sendBookingConfirmedEmail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Sends booking-confirmed notification email to client with the email/booking-confirmed template")
    void should_callMailSenderSend_when_sendBookingConfirmedEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>confirmed</html>");
        Booking booking = buildBookingMock(
                "Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC)
        );
        ArgumentCaptor<String> templateCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendBookingConfirmedEmail("client@example.com", BookingVisit.single(booking));

        verify(templateEngine).process(templateCaptor.capture(), contextCaptor.capture());
        verify(mailSender).send(realMessage);

        assertThat(templateCaptor.getValue()).isEqualTo("email/booking-confirmed");
        assertThat(realMessage.getSubject()).isEqualTo("Бронювання підтверджено");

        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("clientName")).isEqualTo("Тест Клієнт");
        assertThat(captured.getVariable("serviceLabel")).isEqualTo("Послуга");
        assertThat(captured.getVariable("visitHeader")).isNull();
        // UTC 09:00 on 2025-07-01 = Kyiv (UTC+3) 12:00 same date
        assertThat((String) captured.getVariable("startsAt")).isEqualTo("12:00, 1 липня 2025");
    }

    // -------------------------------------------------------------------------
    // sendReviewRequestEmail (Phase 18.5)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("sendReviewRequestEmail renders the review-request template with all vars and a formatted startsAt")
    void should_callMailSenderSend_when_sendReviewRequestEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>review</html>");
        Booking booking = buildBookingMock(
                "Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC)
        );
        String reviewUrl = "https://app.beautica.ua/bookings/abc-123/review";
        ArgumentCaptor<String> templateCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendReviewRequestEmail("client@example.com", booking, reviewUrl);

        verify(templateEngine).process(templateCaptor.capture(), contextCaptor.capture());
        verify(mailSender).send(realMessage);

        assertThat(templateCaptor.getValue()).isEqualTo("email/review-request");
        assertThat(realMessage.getSubject()).isEqualTo("Оцініть візит");

        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("clientName")).isEqualTo("Тест Клієнт");
        assertThat(captured.getVariable("masterName")).isEqualTo("Майстер Іванов");
        assertThat(captured.getVariable("reviewUrl")).isEqualTo(reviewUrl);
        // UTC 09:00 on 2025-07-01 = Kyiv (UTC+3) 12:00 same date — pre-formatted, never a raw datetime.
        assertThat((String) captured.getVariable("startsAt")).isEqualTo("12:00, 1 липня 2025");
    }

    @Test
    @DisplayName("sendReviewRequestEmail rejects an unsafe reviewUrl scheme before any render or send")
    void should_throwIllegalArgument_when_sendReviewRequestEmailReviewUrlSchemeUnsafe() {
        // The scheme guard rejects before the booking graph is touched, so a bare mock suffices
        // (a full buildBookingMock would trip Mockito's strict UnnecessaryStubbingException).
        Booking booking = mock(Booking.class);

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        service.sendReviewRequestEmail("client@example.com", booking, "javascript:alert(1)"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scheme");

        org.mockito.Mockito.verifyNoInteractions(mailSender);
    }

    @Test
    @DisplayName("sendReviewRequestEmail strips CRLF from the To address before setTo is called")
    void should_stripCrlf_when_sendReviewRequestEmailCalledWithInjectedNewline() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>review</html>");
        Booking booking = buildBookingMock(
                "Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC)
        );

        service.sendReviewRequestEmail(
                "client@example.com\r\n", booking, "https://app.beautica.ua/bookings/abc/review");

        assertThat(realMessage.getRecipients(Message.RecipientType.TO))
                .isNotNull()
                .hasSize(1);
        String toHeader = realMessage.getRecipients(Message.RecipientType.TO)[0].toString();
        assertThat(toHeader).doesNotContain("\r");
        assertThat(toHeader).doesNotContain("\n");
        assertThat(toHeader).contains("client@example.com");
    }

    // -------------------------------------------------------------------------
    // sendClosureReminderEmail (Phase 29.5)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("sendClosureReminderEmail renders the closure-reminder template with all vars and a formatted startsAt")
    void should_callMailSenderSend_when_sendClosureReminderEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>closure</html>");
        Booking booking = buildBookingMock(
                "Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC)
        );
        String bookingUrl = "https://app.beautica.ua/bookings/abc-123";
        ArgumentCaptor<String> templateCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendClosureReminderEmail("master@example.com", booking, bookingUrl);

        verify(templateEngine).process(templateCaptor.capture(), contextCaptor.capture());
        verify(mailSender).send(realMessage);

        assertThat(templateCaptor.getValue()).isEqualTo("email/closure-reminder");
        assertThat(realMessage.getSubject()).isEqualTo("Візит завершився — позначте його статус");

        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("clientName")).isEqualTo("Тест Клієнт");
        assertThat(captured.getVariable("bookingUrl")).isEqualTo(bookingUrl);
        // UTC 09:00 on 2025-07-01 = Kyiv (UTC+3) 12:00 same date — pre-formatted, never a raw datetime.
        assertThat((String) captured.getVariable("startsAt")).isEqualTo("12:00, 1 липня 2025");
        // Per the locked track-25 rule, notes are never rendered into a notification — this
        // template must not carry providerComment/clientComment/clientCancellationNote at all.
        assertThat(captured.getVariable("providerComment")).isNull();
        assertThat(captured.getVariable("clientComment")).isNull();
        assertThat(captured.getVariable("clientCancellationNote")).isNull();
    }

    @Test
    @DisplayName("sendClosureReminderEmail rejects an unsafe bookingUrl scheme before any render or send")
    void should_throwIllegalArgument_when_sendClosureReminderEmailBookingUrlSchemeUnsafe() {
        // The scheme guard rejects before the booking graph is touched, so a bare mock suffices
        // (a full buildBookingMock would trip Mockito's strict UnnecessaryStubbingException).
        Booking booking = mock(Booking.class);

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        service.sendClosureReminderEmail("master@example.com", booking, "javascript:alert(1)"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scheme");

        org.mockito.Mockito.verifyNoInteractions(mailSender);
    }

    @Test
    @DisplayName("sendClosureReminderEmail strips CRLF from the To address before setTo is called")
    void should_stripCrlf_when_sendClosureReminderEmailCalledWithInjectedNewline() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>closure</html>");
        Booking booking = buildBookingMock(
                "Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC)
        );

        service.sendClosureReminderEmail(
                "master@example.com\r\n", booking, "https://app.beautica.ua/bookings/abc");

        assertThat(realMessage.getRecipients(Message.RecipientType.TO))
                .isNotNull()
                .hasSize(1);
        String toHeader = realMessage.getRecipients(Message.RecipientType.TO)[0].toString();
        assertThat(toHeader).doesNotContain("\r");
        assertThat(toHeader).doesNotContain("\n");
        assertThat(toHeader).contains("master@example.com");
    }

    // -------------------------------------------------------------------------
    // sendSalonClosedEmail (Phase 269/293)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("sendSalonClosedEmail renders the salon-closed template with all vars and a formatted startsAt")
    void should_callMailSenderSend_when_sendSalonClosedEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>salon-closed</html>");
        Booking booking = buildBookingMock(
                "Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC)
        );
        ArgumentCaptor<String> templateCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendSalonClosedEmail("client@example.com", BookingVisit.single(booking));

        verify(templateEngine).process(templateCaptor.capture(), contextCaptor.capture());
        verify(mailSender).send(realMessage);

        assertThat(templateCaptor.getValue()).isEqualTo("email/salon-closed");
        assertThat(realMessage.getSubject()).isEqualTo("Салон закрито — ваше бронювання скасовано");

        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("clientName")).isEqualTo("Тест Клієнт");
        assertThat(captured.getVariable("serviceLabel")).isEqualTo("Послуга");
        assertThat(captured.getVariable("visitHeader")).isNull();
        // UTC 09:00 on 2025-07-01 = Kyiv (UTC+3) 12:00 same date
        assertThat((String) captured.getVariable("startsAt")).isEqualTo("12:00, 1 липня 2025");
        // D10 pin (mutation-checked, Phase 269 test case 14): per the locked track-25 rule, notes
        // are never rendered into a notification — this template must not carry
        // providerComment/clientComment/clientCancellationNote at all.
        assertThat(captured.getVariable("providerComment")).isNull();
        assertThat(captured.getVariable("clientComment")).isNull();
        assertThat(captured.getVariable("clientCancellationNote")).isNull();
        // Structural half of the same pin — a value-only assertion above would stay green even
        // if a mutant wired in a booking whose note happens to be null too (an unstubbed mock
        // already returns null for every method). Asserting the ACCESSOR is never called is what
        // actually catches "notes wired in" mutants regardless of the stubbed value.
        verify(booking, never()).getProviderComment();
        verify(booking, never()).getClientComment();
        verify(booking, never()).getClientCancellationNote();
    }

    @Test
    @DisplayName("sendSalonClosedEmail passes EVERY declined service of a multi-service visit into "
            + "the template context, with the plural label and the visit-level duration (D12)")
    void should_passEveryService_when_sendSalonClosedEmailCalledForVisit() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>visit</html>");
        OffsetDateTime start = OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC);
        Booking lead = buildBookingMock("Тест", "Клієнт", "Майстер", "Іванов", "Манікюр", start);
        lenient().when(lead.getEndsAt()).thenReturn(start.plusMinutes(45));
        lenient().when(lead.getDurationMinutesAtBooking()).thenReturn(45);
        Booking second = buildVisitItemMock("Педикюр", start.plusMinutes(45), 45);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendSalonClosedEmail("client@example.com", BookingVisit.of(lead, List.of(lead, second)));

        verify(templateEngine).process(anyString(), contextCaptor.capture());
        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("serviceLabel")).isEqualTo("Послуги");
        assertThat((String) captured.getVariable("visitHeader"))
                .isEqualTo(ServiceLineExpectedCopy.visitHeader("вт, 1 липня", "12:00", "13:30"));
        assertThat(lineTexts(captured)).containsExactly(
                ServiceLineExpectedCopy.text("12:00", "Манікюр", "45 хв", "500 ₴"),
                ServiceLineExpectedCopy.text("12:45", "Педикюр", "45 хв", "500 ₴"));
    }

    @Test
    @DisplayName("sendSalonClosedEmail strips CRLF from the To address before setTo is called")
    void should_stripCrlf_when_sendSalonClosedEmailCalledWithInjectedNewline() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>salon-closed</html>");
        Booking booking = buildBookingMock(
                "Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC)
        );

        service.sendSalonClosedEmail("client@example.com\r\n", BookingVisit.single(booking));

        assertThat(realMessage.getRecipients(Message.RecipientType.TO))
                .isNotNull()
                .hasSize(1);
        String toHeader = realMessage.getRecipients(Message.RecipientType.TO)[0].toString();
        assertThat(toHeader).doesNotContain("\r");
        assertThat(toHeader).doesNotContain("\n");
        assertThat(toHeader).contains("client@example.com");
    }

    // -------------------------------------------------------------------------
    // sendMasterRemovedEmail (Phase 298) — sibling of sendSalonClosedEmail, deliberately NOT a
    // reuse (the salon did not close, only the master left it).
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("sendMasterRemovedEmail renders the master-removed template (not salon-closed) "
            + "with all vars and a formatted startsAt")
    void should_callMailSenderSend_when_sendMasterRemovedEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>master-removed</html>");
        Booking booking = buildBookingMock(
                "Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC)
        );
        lenient().when(booking.getSalon()).thenReturn(mock(com.beautica.salon.entity.Salon.class));
        ArgumentCaptor<String> templateCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendMasterRemovedEmail("client@example.com", BookingVisit.single(booking));

        verify(templateEngine).process(templateCaptor.capture(), contextCaptor.capture());
        verify(mailSender).send(realMessage);

        assertThat(templateCaptor.getValue()).isEqualTo("email/master-removed");
        assertThat(realMessage.getSubject())
                .isEqualTo(com.beautica.notification.EmailContentExpectedCopy.SALON_MASTER_REMOVED_SUBJECT);

        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("clientName")).isEqualTo("Тест Клієнт");
        assertThat(captured.getVariable("serviceLabel")).isEqualTo("Послуга");
        assertThat(captured.getVariable("visitHeader")).isNull();
        assertThat((String) captured.getVariable("startsAt")).isEqualTo("12:00, 1 липня 2025");
        // D10 pin, same posture as sendSalonClosedEmail's own case 14.
        assertThat(captured.getVariable("providerComment")).isNull();
        assertThat(captured.getVariable("clientComment")).isNull();
        assertThat(captured.getVariable("clientCancellationNote")).isNull();
        verify(booking, never()).getProviderComment();
        verify(booking, never()).getClientComment();
        verify(booking, never()).getClientCancellationNote();
    }

    @Test
    @DisplayName("sendMasterRemovedEmail passes EVERY declined service of a multi-service visit "
            + "into the template context, with the plural label and the visit-level duration (D12)")
    void should_passEveryService_when_sendMasterRemovedEmailCalledForVisit() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>visit</html>");
        OffsetDateTime start = OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC);
        Booking lead = buildBookingMock("Тест", "Клієнт", "Майстер", "Іванов", "Манікюр", start);
        lenient().when(lead.getEndsAt()).thenReturn(start.plusMinutes(45));
        lenient().when(lead.getDurationMinutesAtBooking()).thenReturn(45);
        Booking second = buildVisitItemMock("Педикюр", start.plusMinutes(45), 45);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendMasterRemovedEmail("client@example.com", BookingVisit.of(lead, List.of(lead, second)));

        verify(templateEngine).process(anyString(), contextCaptor.capture());
        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("serviceLabel")).isEqualTo("Послуги");
        assertThat((String) captured.getVariable("visitHeader"))
                .isEqualTo(ServiceLineExpectedCopy.visitHeader("вт, 1 липня", "12:00", "13:30"));
        assertThat(lineTexts(captured)).containsExactly(
                ServiceLineExpectedCopy.text("12:00", "Манікюр", "45 хв", "500 ₴"),
                ServiceLineExpectedCopy.text("12:45", "Педикюр", "45 хв", "500 ₴"));
    }

    // -------------------------------------------------------------------------
    // sendBookingDeclinedEmail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Sends booking-declined notification email to client and forwards the provider comment to the template")
    void should_callMailSenderSend_when_sendBookingDeclinedEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>declined</html>");
        Booking booking = buildBookingMock(
                "Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC)
        );
        when(booking.getProviderComment()).thenReturn("На жаль, майстер недоступний");
        ArgumentCaptor<String> templateCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendBookingDeclinedEmail("client@example.com", booking);

        verify(templateEngine).process(templateCaptor.capture(), contextCaptor.capture());
        verify(mailSender).send(realMessage);

        assertThat(templateCaptor.getValue()).isEqualTo("email/booking-declined");
        assertThat(realMessage.getSubject()).isEqualTo("Бронювання скасовано");

        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("comment")).isEqualTo("На жаль, майстер недоступний");
        assertThat(captured.getVariable("clientName")).isEqualTo("Тест Клієнт");
        // A per-item decline cancels exactly ONE service line, so the list the template loops over
        // carries exactly that one name and the singular label — the pre-visit rendered shape.
        assertThat(captured.getVariable("serviceLabel")).isEqualTo("Послуга");
    }

    @Test
    @DisplayName("Sends the WHOLE-VISIT declined email naming every cancelled service, with the "
            + "plural label and the lead booking's provider note")
    void should_nameEveryCancelledService_when_sendVisitDeclinedEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>declined</html>");
        OffsetDateTime start = OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC);
        Booking lead = buildBookingMock("Тест", "Клієнт", "Майстер", "Іванов", "Стрижка", start);
        lenient().when(lead.getEndsAt()).thenReturn(start.plusHours(1));
        // Minimal sibling: this e-mail reads nothing off a non-lead item but its ordering key and
        // its service name, so a full fixture would only add stubs the path never touches.
        Booking second = buildVisitItemMock("Фарбування", start.plusHours(1), 60);
        when(lead.getProviderComment()).thenReturn("Майстер захворів");
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendVisitDeclinedEmail("client@example.com",
                BookingVisit.of(lead, List.of(lead, second), BookingStatus.DECLINED));

        verify(templateEngine).process(anyString(), contextCaptor.capture());
        Context captured = (Context) contextCaptor.getValue();
        // The defect: ONE STATUS_CHANGED row describes the whole visit, so naming only the lead
        // left the client believing the second service was still on.
        assertThat(captured.getVariable("serviceLabel")).isEqualTo("Послуги");
        assertThat(captured.getVariable("comment")).isEqualTo("Майстер захворів");
        assertThat((String) captured.getVariable("visitHeader"))
                .isEqualTo(ServiceLineExpectedCopy.visitHeader("вт, 1 липня", "12:00", "14:00"));
        assertThat(lineTexts(captured)).hasSize(2);
    }

    // -------------------------------------------------------------------------
    // sendClientCancelledEmail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Fix D3: sends client-cancelled notification email to master with the ACTUAL "
            + "cancellation note under 'cancellationNote' and, for a booking without an Appointment, "
            + "no booking-creation note (phase 770 D6)")
    void should_callMailSenderSend_when_sendClientCancelledEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>cancelled</html>");
        Booking booking = buildBookingMock(
                "Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC)
        );
        // clientComment = the booking-CREATION note; clientCancellationNote = the ACTUAL
        // cancellation-time note (Fix D2/D3) — deliberately different values so a regression
        // that swaps them back would fail this test immediately.
        lenient().when(booking.getClientComment()).thenReturn("Будь ласка, без ароматизаторів");
        when(booking.getClientCancellationNote()).thenReturn("Змінились плани");
        ArgumentCaptor<String> templateCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendClientCancelledEmail("master@example.com", booking);

        verify(templateEngine).process(templateCaptor.capture(), contextCaptor.capture());
        verify(mailSender).send(realMessage);

        assertThat(templateCaptor.getValue()).isEqualTo("email/booking-cancelled-provider");
        assertThat(realMessage.getSubject()).isEqualTo("Клієнт скасував бронювання");

        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("cancellationNote")).isEqualTo("Змінились плани");
        assertThat(captured.getVariableNames()).map(captured::getVariable)
                .doesNotContain("Будь ласка, без ароматизаторів");
        assertThat(captured.getVariable("clientName")).isEqualTo("Тест Клієнт");
        assertThat(captured.getVariable("masterName")).isEqualTo("Майстер Іванов");
    }

    @Test
    @DisplayName("Phase 770 D6: a booking with an Appointment gets no booking note; the cancellation note stays")
    void should_omitCreationNote_when_cancelledBookingHasAppointment() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>cancelled</html>");
        Booking booking = buildBookingMock("Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC));
        lenient().when(booking.getAppointment()).thenReturn(mock(com.beautica.booking.entity.Appointment.class));
        lenient().when(booking.getClientComment()).thenReturn("Будь ласка, без ароматизаторів");
        when(booking.getClientCancellationNote()).thenReturn("Змінились плани");
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendClientCancelledEmail("master@example.com", booking);

        verify(templateEngine).process(anyString(), contextCaptor.capture());
        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariableNames()).map(captured::getVariable)
                .doesNotContain("Будь ласка, без ароматизаторів");
        assertThat(captured.getVariable("cancellationNote")).isEqualTo("Змінились плани");
    }

    // -------------------------------------------------------------------------
    // Phase 431 — performing-master e-mails for a salon-side reschedule / decline
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Phase 431: sendBookingRescheduledBySalonEmail uses its own template + subject and resolves a "
            + "GUEST by name — never the phone")
    void should_useSalonTemplateAndGuestName_when_sendBookingRescheduledBySalonEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>moved</html>");
        User masterUser = mock(User.class);
        when(masterUser.getFirstName()).thenReturn("Майстер");
        when(masterUser.getLastName()).thenReturn("Іванов");
        ServiceDefinition serviceDefinition = mock(ServiceDefinition.class);
        when(serviceDefinition.getName()).thenReturn("Тест послуга");
        MasterServiceAssignment masterService = mock(MasterServiceAssignment.class);
        when(masterService.getServiceDefinition()).thenReturn(serviceDefinition);
        Booking booking = mock(Booking.class);
        stubFrozenSnapshots(booking, DEFAULT_DURATION_MINUTES);
        when(booking.getClient()).thenReturn(null);
        when(booking.getGuestName()).thenReturn("Гість");
        when(booking.getGuestSurname()).thenReturn("Тестовий");
        when(booking.getMaster()).thenReturn(Master.builder().user(masterUser).build());
        when(booking.getMasterService()).thenReturn(masterService);
        when(booking.getStartsAt()).thenReturn(OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC));
        ArgumentCaptor<String> templateCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendBookingRescheduledBySalonEmail("master@example.com", booking);

        verify(templateEngine).process(templateCaptor.capture(), contextCaptor.capture());
        verify(mailSender).send(realMessage);
        assertThat(templateCaptor.getValue()).isEqualTo("email/booking-rescheduled-by-salon-provider");
        assertThat(realMessage.getSubject()).isEqualTo("Салон переніс бронювання");
        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("clientName")).isEqualTo("Гість Тестовий");
        assertThat(captured.getVariable("masterName")).isEqualTo("Майстер Іванов");
        assertThat(captured.getVariableNames()).noneMatch(name -> name.toLowerCase().contains("phone"))
                .noneMatch(name -> name.toLowerCase().contains("note") || name.toLowerCase().contains("comment"));
        verify(booking, never()).getGuestPhone();
    }

    @Test
    @DisplayName("Phase 431: sendBookingDeclinedBySalonEmail uses its own template + subject, the visit variables "
            + "and no note or phone")
    void should_useSalonTemplateWithoutNotes_when_sendBookingDeclinedBySalonEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>declined</html>");
        Booking booking = buildBookingMock("Тест", "Клієнт", "Майстер", "Іванов", "Тест послуга",
                OffsetDateTime.of(2025, 7, 1, 9, 0, 0, 0, ZoneOffset.UTC));
        ArgumentCaptor<String> templateCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendBookingDeclinedBySalonEmail("master@example.com", BookingVisit.single(booking));

        verify(templateEngine).process(templateCaptor.capture(), contextCaptor.capture());
        assertThat(templateCaptor.getValue()).isEqualTo("email/booking-declined-by-salon-provider");
        assertThat(realMessage.getSubject()).isEqualTo("Салон скасував бронювання");
        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("clientName")).isEqualTo("Тест Клієнт");
        assertThat(captured.getVariable("visitHeader")).isNull();
        assertThat(captured.getVariableNames()).noneMatch(name -> name.toLowerCase().contains("phone"))
                .noneMatch(name -> name.toLowerCase().contains("note") || name.toLowerCase().contains("comment"));
        verify(booking, never()).getProviderComment();
        verify(booking, never()).getGuestPhone();
    }

    // -------------------------------------------------------------------------
    // Error resilience
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("should throw EmailDeliveryException (no PII in message) when mailSender.send throws MailSendException")
    void should_throwEmailDeliveryException_when_mailSenderThrowsMailException() {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>invite</html>");
        doThrow(new MailSendException("SMTP unavailable")).when(mailSender).send(any(MimeMessage.class));

        assertThatThrownBy(() ->
                service.sendRequestDecisionEmail("fail@example.com", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null)
        ).isInstanceOf(EmailDeliveryException.class)
                .hasMessageContaining("email/request-decision")
                .hasMessageNotContaining("fail@example.com")
                .hasNoCause()
                .satisfies(ex -> assertThat(((EmailDeliveryException) ex).isTransientSmtp()).isTrue());
    }

    @Test
    @DisplayName("Phase 374 D5 — BrevoPermanentMailException → NON-transient EmailDeliveryException (not counted by the breaker)")
    void should_throwNonTransient_when_brevoPermanentFailure() {
        when(mailSender.createMimeMessage()).thenReturn(new MimeMessage(Session.getInstance(new Properties())));
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>invite</html>");
        doThrow(new com.beautica.notification.mail.BrevoPermanentMailException("Brevo API HTTP 400 code=invalid_parameter"))
                .when(mailSender).send(any(MimeMessage.class));

        assertThatThrownBy(() ->
                service.sendRequestDecisionEmail("fail@example.com", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null)
        ).isInstanceOf(EmailDeliveryException.class)
                .hasNoCause()
                .hasMessageNotContaining("fail@example.com")
                .satisfies(ex -> assertThat(((EmailDeliveryException) ex).isTransientSmtp()).isFalse());
    }

    @Test
    @DisplayName("Phase 374 D5 — BrevoTransientMailException → transient EmailDeliveryException (feeds the breaker)")
    void should_throwTransient_when_brevoTransientFailure() {
        when(mailSender.createMimeMessage()).thenReturn(new MimeMessage(Session.getInstance(new Properties())));
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>invite</html>");
        doThrow(new com.beautica.notification.mail.BrevoTransientMailException("Brevo API HTTP 503 code=none"))
                .when(mailSender).send(any(MimeMessage.class));

        assertThatThrownBy(() ->
                service.sendRequestDecisionEmail("fail@example.com", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null)
        ).isInstanceOf(EmailDeliveryException.class)
                .satisfies(ex -> assertThat(((EmailDeliveryException) ex).isTransientSmtp()).isTrue());
    }

    @Test
    @DisplayName("Phase 374 D4 — logo-url set → logoSrc is the URL and NO inline part is attached (all three send paths)")
    void should_useHostedLogoWithoutInlinePart_when_logoUrlSet() throws Exception {
        String logoUrl = "https://beautica.app/email/logo.png";
        EmailNotificationService hosted = new EmailNotificationService(mailSender, templateEngine, FROM_ADDRESS,
                new com.beautica.notification.mail.MailTransportProperties(
                        com.beautica.notification.mail.MailTransportKind.BREVO_API, logoUrl));
        List<MimeMessage> sent = new java.util.ArrayList<>();
        when(mailSender.createMimeMessage())
                .thenAnswer(inv -> new MimeMessage(Session.getInstance(new Properties())));
        ArgumentCaptor<IContext> ctx = ArgumentCaptor.forClass(IContext.class);
        when(templateEngine.process(anyString(), ctx.capture())).thenReturn("<html>x</html>");
        org.mockito.Mockito.doAnswer(inv -> sent.add(inv.getArgument(0))).when(mailSender).send(any(MimeMessage.class));
        User user = mock(User.class);
        when(user.getEmail()).thenReturn("u@example.com");

        hosted.sendRequestDecisionEmail("m@example.com", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null);
        hosted.sendPasswordResetOtpEmail(user, "123456");
        hosted.sendVerificationEmail("v@example.com", "654321");

        assertThat(ctx.getAllValues()).hasSize(3)
                .allSatisfy(c -> assertThat(c.getVariable("logoSrc")).isEqualTo(logoUrl));
        assertThat(sent).hasSize(3);
        for (MimeMessage m : sent) {
            m.saveChanges();
            java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
            m.writeTo(raw);
            assertThat(raw.toString()).doesNotContainIgnoringCase("Content-ID");
        }
    }

    @Test
    @DisplayName("Phase 374 D4 — default (no logo-url) → logoSrc is cid:beauticaLogo, inline part still attached")
    void should_keepCidLogo_when_logoUrlBlank() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        ArgumentCaptor<IContext> ctx = ArgumentCaptor.forClass(IContext.class);
        when(templateEngine.process(anyString(), ctx.capture())).thenReturn("<html>x</html>");

        service.sendRequestDecisionEmail("m@example.com", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null);

        assertThat(ctx.getValue().getVariable("logoSrc")).isEqualTo("cid:beauticaLogo");
        realMessage.saveChanges();
        java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
        realMessage.writeTo(raw);
        assertThat(raw.toString()).contains("Content-ID: <beauticaLogo>");
    }

    @Test
    @DisplayName("should throw a NON-transient EmailDeliveryException when the template engine fails to render")
    void should_throwNonTransientEmailDeliveryException_when_templateRenderFails() {
        when(templateEngine.process(anyString(), any(IContext.class)))
                .thenThrow(new org.thymeleaf.exceptions.TemplateProcessingException("bad template"));

        assertThatThrownBy(() ->
                service.sendRequestDecisionEmail("fail@example.com", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null)
        ).isInstanceOf(EmailDeliveryException.class)
                .satisfies(ex -> assertThat(((EmailDeliveryException) ex).isTransientSmtp()).isFalse());
    }

    @Test
    @DisplayName("should throw EmailDeliveryException when MimeMessageHelper setup causes MessagingException")
    void should_throwEmailDeliveryException_when_messagingExceptionThrown() throws MessagingException {
        // Inject a real MessagingException via a mock MimeMessage whose setSubject throws.
        // MimeMessageHelper.setSubject delegates to MimeMessage.setSubject, which is declared
        // to throw MessagingException — exercising the genuine catch (MessagingException | MailException)
        // branch in EmailNotificationService.send().
        MimeMessage mockMessage = mock(MimeMessage.class);
        doThrow(new MessagingException("simulated subject failure"))
                .when(mockMessage).setSubject(anyString(), anyString());
        when(mailSender.createMimeMessage()).thenReturn(mockMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>invite</html>");

        assertThatThrownBy(() ->
                service.sendRequestDecisionEmail("fail@example.com", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null)
        ).isInstanceOf(EmailDeliveryException.class)
                .hasMessageContaining("email/request-decision")
                .hasMessageNotContaining("fail@example.com")
                .hasNoCause();
    }

    // -------------------------------------------------------------------------
    // From / To header
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("should set correct From address header when an e-mail is sent")
    void should_setFromAddress_when_emailSent() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>invite</html>");

        service.sendRequestDecisionEmail("master@example.com", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null);

        assertThat(realMessage.getFrom())
                .isNotNull()
                .hasSize(1);
        assertThat(realMessage.getFrom()[0].toString()).contains(FROM_ADDRESS);
    }

    @Test
    @DisplayName("should set correct To recipient header when an e-mail is sent")
    void should_setToRecipient_when_emailSent() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>invite</html>");

        service.sendRequestDecisionEmail("master@example.com", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null);

        assertThat(realMessage.getRecipients(Message.RecipientType.TO))
                .isNotNull()
                .hasSize(1);
        assertThat(realMessage.getRecipients(Message.RecipientType.TO)[0].toString())
                .contains("master@example.com");
    }

    // -------------------------------------------------------------------------
    // sendVerificationEmail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("should call mailSender.send when sendVerificationEmail is called")
    void should_callMailSenderSend_when_sendVerificationEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>verify</html>");

        service.sendVerificationEmail("user@example.com", "123456");

        verify(templateEngine).process(eq("email/verify-email"), any(IContext.class));
        verify(mailSender).send(realMessage);
    }

    @Test
    @DisplayName("should set Ukrainian subject when sendVerificationEmail is called")
    void should_setSubjectToUkrainian_when_sendVerificationEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>verify</html>");

        service.sendVerificationEmail("user@example.com", "123456");

        assertThat(realMessage.getSubject()).isEqualTo("Код підтвердження Beautica");
    }

    @Test
    @DisplayName("should set correct From address when sendVerificationEmail is called")
    void should_setFromAddress_when_sendVerificationEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>verify</html>");

        service.sendVerificationEmail("user@example.com", "123456");

        assertThat(realMessage.getFrom())
                .isNotNull()
                .hasSize(1);
        assertThat(realMessage.getFrom()[0].toString()).contains(FROM_ADDRESS);
    }

    @Test
    @DisplayName("should set correct To recipient when sendVerificationEmail is called")
    void should_setToRecipient_when_sendVerificationEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>verify</html>");

        service.sendVerificationEmail("user@example.com", "123456");

        assertThat(realMessage.getRecipients(Message.RecipientType.TO))
                .isNotNull()
                .hasSize(1);
        assertThat(realMessage.getRecipients(Message.RecipientType.TO)[0].toString())
                .contains("user@example.com");
    }

    @Test
    @DisplayName("should render code in HTML body when sendVerificationEmail is called")
    void should_renderCodeInBody_when_sendVerificationEmailCalled() throws Exception {
        String expectedCode = "987654";
        String renderedHtml = "<html><body><span>" + expectedCode + "</span></body></html>";
        MimeMessage realMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn(renderedHtml);
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendVerificationEmail("user@example.com", expectedCode);

        verify(templateEngine).process(anyString(), contextCaptor.capture());
        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("code")).isEqualTo(expectedCode);
    }

    @Test
    @DisplayName("should attach logo as CID inline part when sendVerificationEmail is called")
    void should_attachLogoAsCid_when_sendVerificationEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>verify</html>");

        service.sendVerificationEmail("user@example.com", "111111");

        // mailSender.send is mocked — it never calls saveChanges(), so we do it here
        // to flush MimeMessageHelper's in-memory part tree before reading getContent().
        realMessage.saveChanges();

        // MimeMessageHelper with multipart=true produces a MimeMultipart body
        Object content = realMessage.getContent();
        assertThat(content).isInstanceOf(MimeMultipart.class);
        MimeMultipart multipart = (MimeMultipart) content;

        // MimeMessageHelper(message, true) nests: multipart/mixed → multipart/related → [html, image]
        BodyPart relatedBodyPart = multipart.getBodyPart(0);
        MimeMultipart related = (MimeMultipart) relatedBodyPart.getContent();

        boolean foundLogoPart = false;
        for (int i = 0; i < related.getCount(); i++) {
            BodyPart part = related.getBodyPart(i);
            String[] contentIds = part.getHeader("Content-ID");
            String contentType = part.getContentType();
            if (contentIds != null && contentType != null
                    && contentType.startsWith("image/png")
                    && java.util.Arrays.stream(contentIds).anyMatch(id -> id.contains("beauticaLogo"))) {
                foundLogoPart = true;
                break;
            }
        }
        assertThat(foundLogoPart)
                .as("Expected inline image/png with Content-ID beauticaLogo in multipart/related")
                .isTrue();
    }

    @Test
    @DisplayName("should not throw when mailSender.send throws MailException in sendVerificationEmail")
    void should_notThrow_when_mailSenderThrowsMailException_in_sendVerificationEmail() {
        MimeMessage realMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>verify</html>");
        doThrow(new MailSendException("SMTP unavailable")).when(mailSender).send(any(MimeMessage.class));

        assertThatCode(() ->
                service.sendVerificationEmail("fail@example.com", "000000")
        ).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("should not throw when MimeMessage.setSubject throws MessagingException in sendVerificationEmail")
    void should_notThrow_when_messagingExceptionInSendVerificationEmail() throws MessagingException {
        MimeMessage mockMessage = mock(MimeMessage.class);
        doThrow(new MessagingException("simulated header failure"))
                .when(mockMessage).setSubject(anyString(), anyString());
        when(mailSender.createMimeMessage()).thenReturn(mockMessage);

        assertThatCode(() ->
                service.sendVerificationEmail("fail@example.com", "000000")
        ).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("should contain expiry warning in Ukrainian when template is rendered")
    void should_containExpiryWarning_when_templateRendered() throws Exception {
        String fixture = """
                <html>
                  <body>
                    <span>123456</span>
                    <td>Код дійсний протягом 15 хвилин.</td>
                  </body>
                </html>
                """;
        MimeMessage realMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn(fixture);

        service.sendVerificationEmail("user@example.com", "123456");

        realMessage.saveChanges();
        // Extract the text/html body part from multipart/related (inside multipart/mixed)
        MimeMultipart outer = (MimeMultipart) realMessage.getContent();
        MimeMultipart related = (MimeMultipart) outer.getBodyPart(0).getContent();
        String body = (String) related.getBodyPart(0).getContent();
        assertThat(body).contains("15 хвилин");
    }

    @Test
    @DisplayName("should contain CID logo reference in rendered template HTML")
    void should_containCidLogoReference_when_templateRendered() throws Exception {
        String fixture = """
                <html>
                  <body>
                    <img src="cid:beauticaLogo" alt="Beautica" width="64" height="64"/>
                    <span>123456</span>
                  </body>
                </html>
                """;
        MimeMessage realMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn(fixture);

        service.sendVerificationEmail("user@example.com", "123456");

        realMessage.saveChanges();
        MimeMultipart outer = (MimeMultipart) realMessage.getContent();
        MimeMultipart related = (MimeMultipart) outer.getBodyPart(0).getContent();
        String body = (String) related.getBodyPart(0).getContent();
        assertThat(body).contains("src=\"cid:beauticaLogo\"");
    }

    // -------------------------------------------------------------------------
    // sendPasswordResetOtpEmail (Phase A4 — replaces sendPasswordResetEmail)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("sendPasswordResetOtpEmail — calls mailSender.send and uses email/reset-password-otp template")
    void should_callMailSenderSend_when_sendPasswordResetOtpEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>reset</html>");
        ArgumentCaptor<String> templateCaptor = ArgumentCaptor.forClass(String.class);

        service.sendPasswordResetOtpEmail(buildUser("user@example.com", "Anna"), "123456");

        verify(templateEngine).process(templateCaptor.capture(), any(IContext.class));
        verify(mailSender).send(realMessage);
        assertThat(templateCaptor.getValue())
                .as("template name must be email/reset-password-otp")
                .isEqualTo("email/reset-password-otp");
    }

    @Test
    @DisplayName("sendPasswordResetOtpEmail — subject is Ukrainian 'Код для скидання паролю Beautica'")
    void should_setUkrainianSubject_when_sendPasswordResetOtpEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>reset</html>");

        service.sendPasswordResetOtpEmail(buildUser("user@example.com", "Anna"), "123456");

        assertThat(realMessage.getSubject())
                .as("subject must be the Ukrainian reset-password-otp heading")
                .isEqualTo("Код для скидання паролю Beautica");
    }

    @Test
    @DisplayName("sendPasswordResetOtpEmail — From header contains configured noreply address")
    void should_setFromAddress_when_sendPasswordResetOtpEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>reset</html>");

        service.sendPasswordResetOtpEmail(buildUser("user@example.com", "Anna"), "123456");

        assertThat(realMessage.getFrom())
                .as("From: must be set")
                .isNotNull()
                .hasSize(1);
        assertThat(realMessage.getFrom()[0].toString())
                .as("From: must contain the noreply address")
                .contains(FROM_ADDRESS);
    }

    @Test
    @DisplayName("sendPasswordResetOtpEmail — To header contains the user's email address")
    void should_setToRecipient_when_sendPasswordResetOtpEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>reset</html>");

        service.sendPasswordResetOtpEmail(buildUser("reset-user@example.com", "Anna"), "123456");

        assertThat(realMessage.getRecipients(jakarta.mail.Message.RecipientType.TO))
                .as("To: must contain exactly the recipient's email")
                .isNotNull()
                .hasSize(1);
        assertThat(realMessage.getRecipients(jakarta.mail.Message.RecipientType.TO)[0].toString())
                .as("To: must contain the target address")
                .contains("reset-user@example.com");
    }

    @Test
    @DisplayName("sendPasswordResetOtpEmail — passes the raw OTP to Thymeleaf context variable 'code'")
    void should_passCodeToContext_when_sendPasswordResetOtpEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>reset</html>");
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendPasswordResetOtpEmail(buildUser("user@example.com", "Anna"), "654321");

        verify(templateEngine).process(anyString(), contextCaptor.capture());
        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("code"))
                .as("context variable 'code' must equal the raw OTP passed in")
                .isEqualTo("654321");
    }

    @Test
    @DisplayName("sendPasswordResetOtpEmail — does not pass a 'firstName' context variable (dead/PII-avoidance, template does not use it)")
    void should_notPassFirstNameToContext_when_sendPasswordResetOtpEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>reset</html>");
        ArgumentCaptor<IContext> contextCaptor = ArgumentCaptor.forClass(IContext.class);

        service.sendPasswordResetOtpEmail(buildUser("user@example.com", "Anna"), "654321");

        verify(templateEngine).process(anyString(), contextCaptor.capture());
        Context captured = (Context) contextCaptor.getValue();
        assertThat(captured.getVariable("firstName"))
                .as("firstName must not be set — reset-password-otp.html never references it")
                .isNull();
    }

    @Test
    @DisplayName("sendPasswordResetOtpEmail — MimeMessage is multipart/related with inline image/png CID beauticaLogo")
    void should_attachLogoAsCid_when_sendPasswordResetOtpEmailCalled() throws Exception {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>reset</html>");

        service.sendPasswordResetOtpEmail(buildUser("user@example.com", "Anna"), "123456");

        realMessage.saveChanges();
        Object content = realMessage.getContent();
        assertThat(content)
                .as("MimeMessageHelper(multipart=true) must produce a MimeMultipart body")
                .isInstanceOf(MimeMultipart.class);
        MimeMultipart outer = (MimeMultipart) content;
        MimeMultipart related = (MimeMultipart) outer.getBodyPart(0).getContent();

        boolean foundLogoPart = false;
        for (int i = 0; i < related.getCount(); i++) {
            BodyPart part = related.getBodyPart(i);
            String[] contentIds = part.getHeader("Content-ID");
            String contentType = part.getContentType();
            if (contentIds != null && contentType != null
                    && contentType.startsWith("image/png")
                    && java.util.Arrays.stream(contentIds)
                            .anyMatch(id -> id.contains("beauticaLogo"))) {
                foundLogoPart = true;
                break;
            }
        }
        assertThat(foundLogoPart)
                .as("Expected inline image/png with Content-ID beauticaLogo in multipart/related")
                .isTrue();
    }

    @Test
    @DisplayName("sendPasswordResetOtpEmail — does not throw when mailSender.send throws MailSendException")
    void should_notThrow_when_mailSenderThrowsMailException_in_sendPasswordResetOtpEmail() {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>reset</html>");
        doThrow(new MailSendException("SMTP unavailable")).when(mailSender).send(any(MimeMessage.class));

        assertThatCode(() ->
                service.sendPasswordResetOtpEmail(buildUser("user@example.com", "Anna"), "123456")
        ).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("sendPasswordResetOtpEmail — does not throw when MimeMessage.setSubject throws MessagingException")
    void should_notThrow_when_messagingExceptionIn_sendPasswordResetOtpEmail() throws MessagingException {
        MimeMessage mockMessage = mock(MimeMessage.class);
        doThrow(new MessagingException("simulated header failure"))
                .when(mockMessage).setSubject(anyString(), anyString());
        when(mailSender.createMimeMessage()).thenReturn(mockMessage);

        assertThatCode(() ->
                service.sendPasswordResetOtpEmail(buildUser("user@example.com", "Anna"), "123456")
        ).doesNotThrowAnyException();
    }

    // -------------------------------------------------------------------------
    // CRLF-strip (header injection defence)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("should strip CRLF from To address in sendPasswordResetOtpEmail before setTo is called")
    void should_stripCrlf_when_sendPasswordResetOtpEmailCalledWithInjectedNewline() throws Exception {
        // Use an address that is valid after CRLF stripping so MimeMessageHelper.setTo() succeeds
        // and we can assert the header was populated without the injected control characters.
        // "user@example.com\r\n" → stripped → "user@example.com" (valid RFC 5321 address).
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>reset</html>");

        service.sendPasswordResetOtpEmail(buildUser("user@example.com\r\n", "Anna"), "123456");

        assertThat(realMessage.getRecipients(Message.RecipientType.TO))
                .as("To header must be set (CRLF stripped, address remains valid)")
                .isNotNull()
                .hasSize(1);
        String toHeader = realMessage.getRecipients(Message.RecipientType.TO)[0].toString();
        assertThat(toHeader).doesNotContain("\r");
        assertThat(toHeader).doesNotContain("\n");
        assertThat(toHeader).contains("user@example.com");
    }

    @Test
    @DisplayName("should strip CRLF from To address in sendVerificationEmail before setTo is called")
    void should_stripCrlf_when_sendVerificationEmailCalledWithInjectedNewline() throws Exception {
        // Use an address that is valid after CRLF stripping so MimeMessageHelper.setTo() succeeds.
        // "user@example.com\r\n" → stripped → "user@example.com" (valid RFC 5321 address).
        MimeMessage realMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>verify</html>");

        service.sendVerificationEmail(
                "user@example.com\r\n",
                "123456");

        assertThat(realMessage.getRecipients(Message.RecipientType.TO))
                .as("To header must be set (CRLF stripped, address remains valid)")
                .isNotNull()
                .hasSize(1);
        String toHeader = realMessage.getRecipients(Message.RecipientType.TO)[0].toString();
        assertThat(toHeader).doesNotContain("\r");
        assertThat(toHeader).doesNotContain("\n");
        assertThat(toHeader).contains("user@example.com");
    }

    @Test
    @DisplayName("should strip CRLF from To address in send() helper before setTo is called (via sendRequestDecisionEmail)")
    void should_stripCrlf_when_sendHelperCalledWithInjectedNewline() throws Exception {
        // Use an address that is valid after newline stripping so MimeMessageHelper.setTo() succeeds.
        // "master@example.com\n" → stripped → "master@example.com" (valid RFC 5321 address).
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>invite</html>");

        service.sendRequestDecisionEmail("master@example.com\n", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null);

        assertThat(realMessage.getRecipients(Message.RecipientType.TO))
                .as("To header must be set (newline stripped, address remains valid)")
                .isNotNull()
                .hasSize(1);
        String toHeader = realMessage.getRecipients(Message.RecipientType.TO)[0].toString();
        assertThat(toHeader).doesNotContain("\r");
        assertThat(toHeader).doesNotContain("\n");
        assertThat(toHeader).contains("master@example.com");
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /**
     * Builds a minimal mock Booking with the full association chain needed by EmailNotificationService.
     * Mock chain: booking -> client (User), master (Master -> User), masterService (MasterServiceAssignment -> ServiceDefinition).
     *
     * Master-chain stubs are {@code lenient} because {@code sendBookingConfirmedEmail} and
     * {@code sendBookingDeclinedEmail} do not access the master, so strict Mockito would raise
     * {@code UnnecessaryStubbingException} in those test methods.
     */
    private Booking buildBookingMock(
            String clientFirstName, String clientLastName,
            String masterFirstName, String masterLastName,
            String serviceName,
            OffsetDateTime startsAt
    ) {
        User clientUser = mock(User.class);
        when(clientUser.getFirstName()).thenReturn(clientFirstName);
        when(clientUser.getLastName()).thenReturn(clientLastName);

        User masterUser = mock(User.class);
        lenient().when(masterUser.getFirstName()).thenReturn(masterFirstName);
        lenient().when(masterUser.getLastName()).thenReturn(masterLastName);

        // A REAL Master, not a mock (phase 294): the email templates read the provider's name via
        // Master#displayFirstName()/#displayLastName(). Only a real instance runs that
        // attached-vs-detached branch; stubbing the accessors would assert the fixture, not the code.
        Master master = Master.builder().user(masterUser).build();

        ServiceDefinition serviceDefinition = mock(ServiceDefinition.class);
        when(serviceDefinition.getName()).thenReturn(serviceName);

        MasterServiceAssignment masterService = mock(MasterServiceAssignment.class);
        when(masterService.getServiceDefinition()).thenReturn(serviceDefinition);

        Booking booking = mock(Booking.class);
        when(booking.getClient()).thenReturn(clientUser);
        lenient().when(booking.getMaster()).thenReturn(master);
        when(booking.getMasterService()).thenReturn(masterService);
        lenient().when(booking.getStartsAt()).thenReturn(startsAt);
        stubFrozenSnapshots(booking, DEFAULT_DURATION_MINUTES);

        return booking;
    }

    /**
     * A sibling booking of a multi-service visit — only the fields {@link BookingVisit} reads are
     * stubbed (service name, start, end, frozen duration). Recipient/master data lives on the lead.
     */
    private Booking buildVisitItemMock(String serviceName, OffsetDateTime startsAt, int durationMinutes) {
        ServiceDefinition serviceDefinition = mock(ServiceDefinition.class);
        lenient().when(serviceDefinition.getName()).thenReturn(serviceName);
        MasterServiceAssignment masterService = mock(MasterServiceAssignment.class);
        lenient().when(masterService.getServiceDefinition()).thenReturn(serviceDefinition);

        Booking booking = mock(Booking.class);
        lenient().when(booking.getId()).thenReturn(java.util.UUID.randomUUID());
        lenient().when(booking.getMasterService()).thenReturn(masterService);
        lenient().when(booking.getStartsAt()).thenReturn(startsAt);
        lenient().when(booking.getEndsAt()).thenReturn(startsAt.plusMinutes(durationMinutes));
        stubFrozenSnapshots(booking, durationMinutes);
        return booking;
    }

    /** Frozen price (a 500–700 band is set per test where needed) and duration the e-mail service lines read. */
    private static List<String> lineTexts(Context captured) {
        @SuppressWarnings("unchecked")
        List<ServiceLine> lines = (List<ServiceLine>) captured.getVariable("serviceLines");
        return lines.stream().map(ServiceLine::text).toList();
    }

    private static void stubFrozenSnapshots(Booking booking, int durationMinutes) {
        lenient().when(booking.getPriceAtBooking()).thenReturn(BigDecimal.valueOf(500));
        lenient().when(booking.getDurationMinutesAtBooking()).thenReturn(durationMinutes);
    }

    /**
     * Builds a real (non-mock) {@link User} for {@code sendPasswordResetOtpEmail} tests —
     * only {@code getEmail()} / {@code getFirstName()} are read by the service, both plain
     * constructor-set fields, so a real instance is simpler than mocking.
     */
    private User buildUser(String email, String firstName) {
        return new User(email, "hash", Role.CLIENT, firstName, "Test", null);
    }

    // ── phase 441: ERROR level at every MailSendFailures call site ───────────────

    private java.util.List<ch.qos.logback.classic.spi.ILoggingEvent> logsOf(Runnable action) {
        ch.qos.logback.classic.Logger serviceLogger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(EmailNotificationService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        serviceLogger.addAppender(appender);
        try {
            action.run();
        } finally {
            serviceLogger.detachAppender(appender);
            appender.stop();
        }
        return appender.list;
    }

    private void stubSendFailure(RuntimeException failure) {
        when(mailSender.createMimeMessage()).thenReturn(new MimeMessage(Session.getInstance(new Properties())));
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>x</html>");
        doThrow(failure).when(mailSender).send(any(MimeMessage.class));
    }

    private static java.util.List<String> errorLines(java.util.List<ch.qos.logback.classic.spi.ILoggingEvent> events) {
        return events.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    @DisplayName("phase 441: password-reset OTP SMTP failure — exactly one brevo-smtp ERROR, no address")
    void should_logOneBrevoSmtpError_when_passwordResetOtpSendFails() {
        stubSendFailure(new MailSendException("550 rejected u441@example.com"));
        User user = mock(User.class);
        when(user.getEmail()).thenReturn("u441@example.com");

        var events = logsOf(() -> service.sendPasswordResetOtpEmail(user, "123456"));

        assertThat(errorLines(events)).containsExactly("External call failed service=brevo-smtp op=send http=- "
                + "reason=rejected to=- detail=email/reset-password-otp MailSendException");
        assertThat(events).noneMatch(e -> e.getFormattedMessage().contains("u441@example.com"));
    }

    @Test
    @DisplayName("phase 441: verify-email SMTP failure — exactly one brevo-smtp ERROR")
    void should_logOneBrevoSmtpError_when_verificationEmailSendFails() {
        stubSendFailure(new MailSendException("550 rejected"));

        var events = logsOf(() -> service.sendVerificationEmail("v441@example.com", "654321"));

        assertThat(errorLines(events)).containsExactly("External call failed service=brevo-smtp op=send http=- "
                + "reason=rejected to=- detail=email/verify-email MailSendException");
    }

    @Test
    @DisplayName("phase 441: outbox template send, SMTP failure — exactly one brevo-smtp ERROR, then EmailDeliveryException")
    void should_logOneBrevoSmtpError_when_templateSendFailsOverSmtp() {
        stubSendFailure(new MailSendException("550 rejected"));

        var events = logsOf(() -> assertThatThrownBy(() ->
                service.sendRequestDecisionEmail("i441@example.com", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null))
                .isInstanceOf(EmailDeliveryException.class));

        assertThat(errorLines(events)).containsExactly("External call failed service=brevo-smtp op=send http=- "
                + "reason=rejected to=- detail=email/request-decision MailSendException");
    }

    @Test
    @DisplayName("phase 441: outbox template send, Brevo API permanent failure — WARN only, no second ERROR")
    void should_logNoError_when_templateSendFailsOverBrevoApi() {
        stubSendFailure(new com.beautica.notification.mail.BrevoPermanentMailException("Brevo API HTTP 400"));

        var events = logsOf(() -> assertThatThrownBy(() ->
                service.sendRequestDecisionEmail("i441@example.com", RequestKind.CATEGORY_REQUEST, true, "Манікюр", null))
                .isInstanceOf(EmailDeliveryException.class));

        assertThat(errorLines(events)).as("BrevoApiMailSender already logged the ERROR").isEmpty();
        assertThat(events).anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                && e.getFormattedMessage().contains("reported by the brevo-api transport"));
    }

    // -------------------------------------------------------------------------
    // Phase 491 — sendRequestDecisionEmail (real Thymeleaf engine: escaping is the point)
    // -------------------------------------------------------------------------

    /** The real classpath Thymeleaf engine (phase 491; shared with phase 494 when a second suite needed it). */
    private static SpringTemplateEngine realEngine() {
        var resolver = new org.thymeleaf.templateresolver.ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(org.thymeleaf.templatemode.TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        return engine;
    }

    private MimeMessage sendDecisionWithRealEngine(RequestKind kind, boolean approved, String name, String reason) {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        new EmailNotificationService(mailSender, realEngine(), FROM_ADDRESS)
                .sendRequestDecisionEmail("requester@example.com", kind, approved, name, reason);
        verify(mailSender).send(realMessage);
        return realMessage;
    }

    private static String htmlOf(MimeMessage message) throws Exception {
        message.saveChanges();
        MimeMultipart outer = (MimeMultipart) message.getContent();
        MimeMultipart related = (MimeMultipart) outer.getBodyPart(0).getContent();
        return (String) related.getBodyPart(0).getContent();
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0} approved={1}")
    @org.junit.jupiter.params.provider.CsvSource({
            "CATEGORY_REQUEST, true",
            "CATEGORY_REQUEST, false",
            "SERVICE_TYPE_SUGGESTION, true",
            "SERVICE_TYPE_SUGGESTION, false"
    })
    @DisplayName("Phase 491: the four Ukrainian subjects by kind × decision")
    void should_setDecisionSubject_when_sendRequestDecisionEmailCalled(RequestKind kind, boolean approved)
            throws Exception {
        MimeMessage message = sendDecisionWithRealEngine(kind, approved, "Нейл-арт", null);

        assertThat(message.getSubject())
                .isEqualTo(RequestDecisionEmailExpectedCopy.subject(kind, approved, "Нейл-арт"));
        assertThat(message.getAllRecipients()).extracting(Object::toString).containsExactly("requester@example.com");
    }

    @Test
    @DisplayName("Phase 491: an approve renders the approve copy and no reason block, even if a reason is passed")
    void should_renderNoReasonBlock_when_approved() throws Exception {
        String html = htmlOf(sendDecisionWithRealEngine(RequestKind.SERVICE_TYPE_SUGGESTION, true, "Балаяж", "ignored"));

        assertThat(html)
                .contains(RequestDecisionEmailExpectedCopy.bodyLine(RequestKind.SERVICE_TYPE_SUGGESTION, true, "Балаяж"))
                .doesNotContain(RequestDecisionEmailExpectedCopy.REASON_MARKER)
                .doesNotContain("ignored")
                .doesNotContain(RequestDecisionEmailExpectedCopy.bodyLine(
                        RequestKind.SERVICE_TYPE_SUGGESTION, false, "Балаяж"));
    }

    @Test
    @DisplayName("Phase 491: a reject with a reason shows «Причина: …»")
    void should_renderReason_when_rejectedWithReason() throws Exception {
        String html = htmlOf(sendDecisionWithRealEngine(RequestKind.CATEGORY_REQUEST, false, "Нейл-арт", "дублікат"));

        assertThat(html)
                .contains(RequestDecisionEmailExpectedCopy.bodyLine(RequestKind.CATEGORY_REQUEST, false, "Нейл-арт"))
                .contains(RequestDecisionEmailExpectedCopy.reasonLine("дублікат"));
    }

    @Test
    @DisplayName("Phase 491: a reject without a reason (null or blank) has no Причина line")
    void should_renderNoReasonLine_when_rejectedWithoutReason() throws Exception {
        String nullReason = htmlOf(sendDecisionWithRealEngine(RequestKind.CATEGORY_REQUEST, false, "Нейл-арт", null));

        assertThat(nullReason)
                .contains(RequestDecisionEmailExpectedCopy.bodyLine(RequestKind.CATEGORY_REQUEST, false, "Нейл-арт"))
                .doesNotContain(RequestDecisionEmailExpectedCopy.REASON_MARKER);
    }

    @Test
    @DisplayName("Phase 491: a blank reason renders no Причина line")
    void should_renderNoReasonLine_when_rejectedWithBlankReason() throws Exception {
        String blankReason = htmlOf(sendDecisionWithRealEngine(RequestKind.CATEGORY_REQUEST, false, "Нейл-арт", "   "));

        assertThat(blankReason).doesNotContain(RequestDecisionEmailExpectedCopy.REASON_MARKER);
    }

    @Test
    @DisplayName("Phase 491: the reason is HTML-escaped (th:text, never th:utext)")
    void should_escapeReason_when_reasonCarriesMarkup() throws Exception {
        String html = htmlOf(sendDecisionWithRealEngine(RequestKind.CATEGORY_REQUEST, false, "Нейл-арт", "<b>x</b>&\""));

        assertThat(html)
                .contains(RequestDecisionEmailExpectedCopy.reasonLine("&lt;b&gt;x&lt;/b&gt;&amp;&quot;"))
                .doesNotContain("<b>x</b>");
    }

    @Test
    @DisplayName("Phase 491: CR/LF in the name are stripped from the subject header")
    void should_stripCrLfFromSubjectName_when_nameCarriesLineBreaks() throws Exception {
        MimeMessage message = sendDecisionWithRealEngine(RequestKind.CATEGORY_REQUEST, true, "Нейл\r\n-арт", null);

        assertThat(message.getSubject())
                .isEqualTo(RequestDecisionEmailExpectedCopy.subject(RequestKind.CATEGORY_REQUEST, true, "Нейл-арт"));
    }

    // -------------------------------------------------------------------------
    // Phase 494 — sendBookingReminderEmail (real Thymeleaf engine: copy + escaping)
    // -------------------------------------------------------------------------

    /** 07:30Z on 2 June = 10:30 Kyiv (EEST, UTC+3) — the subject must show Kyiv, not UTC, time. */
    private static final OffsetDateTime REMINDER_START = OffsetDateTime.parse("2026-06-02T07:30:00Z");

    private MimeMessage sendReminderWithRealEngine(Booking booking, ReminderKind kind) {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        new EmailNotificationService(mailSender, realEngine(), FROM_ADDRESS)
                .sendBookingReminderEmail("client@example.com", booking, kind);
        verify(mailSender).send(realMessage);
        return realMessage;
    }

    private Booking reminderBooking(String serviceName, com.beautica.salon.entity.Salon salon) {
        Booking booking = buildBookingMock("Олена", "Коваль", "Марія", "Левченко", serviceName, REMINDER_START);
        lenient().when(booking.getSalon()).thenReturn(salon);
        return booking;
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.EnumSource(ReminderKind.class)
    @DisplayName("Phase 494: the reminder subject names the day and the KYIV start time")
    void should_setKyivTimeSubject_when_sendBookingReminderEmailCalled(ReminderKind kind) throws Exception {
        // Act
        MimeMessage message = sendReminderWithRealEngine(reminderBooking("Манікюр", null), kind);

        // Assert
        assertThat(message.getSubject()).isEqualTo(BookingReminderEmailExpectedCopy.subject(kind, "10:30"));
        assertThat(message.getAllRecipients()).extracting(Object::toString).containsExactly("client@example.com");
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.EnumSource(ReminderKind.class)
    @DisplayName("Phase 494: the body carries the kind's copy, service, master and Kyiv date/time — not the other kind's")
    void should_renderKindCopyAndDetails_when_sendBookingReminderEmailCalled(ReminderKind kind) throws Exception {
        // Arrange
        ReminderKind other = kind == ReminderKind.H24 ? ReminderKind.H2 : ReminderKind.H24;

        // Act
        String html = htmlOf(sendReminderWithRealEngine(reminderBooking("Манікюр", null), kind));

        // Assert
        assertThat(html)
                .contains(BookingReminderEmailExpectedCopy.heading(kind))
                .contains(BookingReminderEmailExpectedCopy.leadLine(kind))
                .doesNotContain(BookingReminderEmailExpectedCopy.heading(other))
                .contains("Манікюр", "Марія Левченко", "Олена Коваль", "10:30, 2 червня 2026");
    }

    @Test
    @DisplayName("Phase 494: provider-authored text (service, salon, address) is HTML-escaped, never markup")
    void should_escapeProviderText_when_sendBookingReminderEmailCalled() throws Exception {
        // Arrange
        com.beautica.salon.entity.Salon salon = mock(com.beautica.salon.entity.Salon.class);
        when(salon.getName()).thenReturn("Salon <b>X</b>");
        when(salon.getStreet()).thenReturn("Хрещатик <img src=x>");
        when(salon.getBuildingNo()).thenReturn("10");
        Booking booking = reminderBooking("<script>alert(1)</script>", salon);

        // Act
        String html = htmlOf(sendReminderWithRealEngine(booking, ReminderKind.H24));

        // Assert
        assertThat(html)
                .doesNotContain("<script>", "<b>X</b>", "<img src=x>")
                .contains("&lt;script&gt;alert(1)&lt;/script&gt;", "Salon &lt;b&gt;X&lt;/b&gt;",
                        "Хрещатик &lt;img src=x&gt; 10");
    }

    @Test
    @DisplayName("Phase 494: no salon and no address → the Салон and Адреса rows are omitted")
    void should_omitSalonAndAddressRows_when_noneKnown() throws Exception {
        // Act
        String html = htmlOf(sendReminderWithRealEngine(reminderBooking("Манікюр", null), ReminderKind.H2));

        // Assert
        assertThat(html).doesNotContain("Салон", "Адреса", "Як знайти");
    }

    // -------------------------------------------------------------------------
    // Phase 496 — .ics attachments + registered-client receipts (NTF-49, NTF-50)
    // -------------------------------------------------------------------------

    /** 07:00Z on 20 May = 10:00 Kyiv (EEST, UTC+3). */
    private static final OffsetDateTime ICS_START = OffsetDateTime.parse("2026-05-20T07:00:00Z");
    private static final java.time.Instant ICS_NOW = java.time.Instant.parse("2026-05-01T09:30:15Z");
    private static final java.time.Instant ICS_UPDATED_AT = java.time.Instant.parse("2026-01-01T00:01:40Z");
    private static final String ICS_CLIENT_EMAIL = "olena@example.com";

    private EmailNotificationService icsService() {
        return new EmailNotificationService(mailSender, realEngine(), FROM_ADDRESS, null,
                java.time.Clock.fixed(ICS_NOW, ZoneOffset.UTC));
    }

    private MimeMessage stubRealMessage() {
        MimeMessage realMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(realMessage);
        return realMessage;
    }

    /** A complete booking mock, as the drain's graph load hands it over: id, times, status, client, updatedAt. */
    private Booking icsBooking(String serviceName, OffsetDateTime startsAt, BookingStatus status) {
        Booking booking = buildBookingMock("Олена", "Коваль", "Марія", "Левченко", serviceName, startsAt);
        User client = booking.getClient();
        lenient().when(client.getEmail()).thenReturn(ICS_CLIENT_EMAIL);
        lenient().when(booking.getId()).thenReturn(java.util.UUID.randomUUID());
        lenient().when(booking.getEndsAt()).thenReturn(startsAt.plusMinutes(60));
        lenient().when(booking.getStatus()).thenReturn(status);
        lenient().when(booking.getUpdatedAt()).thenReturn(ICS_UPDATED_AT);
        return booking;
    }

    private static List<jakarta.mail.Part> attachmentsOf(MimeMessage message) throws Exception {
        return com.beautica.support.MimeMessageBodies.attachmentsOf(message);
    }

    private static String icsText(jakarta.mail.Part part) throws Exception {
        return com.beautica.support.MimeMessageBodies.textOf(part);
    }

    @Test
    @DisplayName("Phase 496: booking-confirmed carries ONE REQUEST .ics — text/calendar; method=REQUEST, beautica-booking.ics")
    void should_attachRequestIcs_when_sendBookingConfirmedEmailCalled() throws Exception {
        // Arrange
        MimeMessage message = stubRealMessage();
        Booking booking = icsBooking("Манікюр", ICS_START, BookingStatus.CONFIRMED);

        // Act
        icsService().sendBookingConfirmedEmail(ICS_CLIENT_EMAIL, BookingVisit.single(booking));

        // Assert
        assertThat(message.getSubject()).isEqualTo(com.beautica.notification.ClientReceiptEmailExpectedCopy.CONFIRMED_SUBJECT);
        List<jakarta.mail.Part> attachments = attachmentsOf(message);
        assertThat(attachments).hasSize(1);
        jakarta.mail.Part part = attachments.get(0);
        assertThat(part.getFileName()).isEqualTo(com.beautica.notification.BookingIcsExpectedContent.FILE_NAME);
        assertThat(part.getContentType()).startsWith(com.beautica.notification.BookingIcsExpectedContent.CONTENT_TYPE_PREFIX)
                .containsIgnoringCase("method=REQUEST").containsIgnoringCase("charset=UTF-8");
        String ics = icsText(part);
        assertThat(com.beautica.notification.BookingIcsExpectedContent.lines(ics)).contains(
                com.beautica.notification.BookingIcsExpectedContent.METHOD_REQUEST,
                com.beautica.notification.BookingIcsExpectedContent.uidLine(booking.getId()),
                com.beautica.notification.BookingIcsExpectedContent.ORGANIZER_PREFIX + FROM_ADDRESS,
                "DTSTAMP:20260501T093015Z", "DTSTART:20260520T070000Z", "DTEND:20260520T080000Z", "SEQUENCE:100");
        assertThat(com.beautica.notification.BookingIcsExpectedContent.property(ics, "ATTENDEE"))
                .hasValue("mailto:" + ICS_CLIENT_EMAIL);
    }

    @Test
    @DisplayName("Phase 496: a two-service confirmed visit gets one REQUEST .ics per booking (own UID each)")
    void should_attachOneIcsPerBooking_when_confirmedVisitHasTwoServices() throws Exception {
        // Arrange
        MimeMessage message = stubRealMessage();
        Booking lead = icsBooking("Манікюр", ICS_START, BookingStatus.CONFIRMED);
        Booking second = icsBooking("Педикюр", ICS_START.plusMinutes(60), BookingStatus.CONFIRMED);
        lenient().when(lead.getDurationMinutesAtBooking()).thenReturn(60);
        lenient().when(second.getDurationMinutesAtBooking()).thenReturn(60);

        // Act
        icsService().sendBookingConfirmedEmail(ICS_CLIENT_EMAIL, BookingVisit.of(lead, List.of(lead, second)));

        // Assert
        List<jakarta.mail.Part> attachments = attachmentsOf(message);
        assertThat(attachments).extracting(jakarta.mail.Part::getFileName).containsExactly(
                com.beautica.notification.BookingIcsExpectedContent.FILE_NAME,
                com.beautica.notification.BookingIcsExpectedContent.SECOND_FILE_NAME);
        assertThat(icsText(attachments.get(0))).contains(com.beautica.notification.BookingIcsExpectedContent.uidLine(lead.getId()));
        assertThat(icsText(attachments.get(1))).contains(com.beautica.notification.BookingIcsExpectedContent.uidLine(second.getId()));
    }

    @Test
    @DisplayName("Phase 496: booking-declined carries a CANCEL .ics — method=CANCEL, STATUS:CANCELLED")
    void should_attachCancelIcs_when_sendBookingDeclinedEmailCalled() throws Exception {
        // Arrange
        MimeMessage message = stubRealMessage();
        Booking booking = icsBooking("Манікюр", ICS_START, BookingStatus.DECLINED);

        // Act
        icsService().sendBookingDeclinedEmail(ICS_CLIENT_EMAIL, booking);

        // Assert
        assertThat(message.getSubject()).isEqualTo(com.beautica.notification.ClientReceiptEmailExpectedCopy.DECLINED_SUBJECT);
        List<jakarta.mail.Part> attachments = attachmentsOf(message);
        assertThat(attachments).singleElement().satisfies(part ->
                assertThat(part.getContentType()).containsIgnoringCase("method=CANCEL"));
        assertThat(com.beautica.notification.BookingIcsExpectedContent.lines(icsText(attachments.get(0)))).contains(
                com.beautica.notification.BookingIcsExpectedContent.METHOD_CANCEL,
                com.beautica.notification.BookingIcsExpectedContent.STATUS_CANCELLED);
    }

    @Test
    @DisplayName("Phase 496: send(..., null attachment) is the old behaviour — no attachment part at all")
    void should_sendWithoutAttachment_when_icsAttachmentNull() throws Exception {
        // Arrange
        MimeMessage message = stubRealMessage();
        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<html>x</html>");

        // Act
        service.send("someone@example.com", "Тема", "email/anything", new Context(),
                (com.beautica.notification.ics.IcsAttachment) null);

        // Assert
        verify(mailSender).send(message);
        assertThat(attachmentsOf(message)).isEmpty();
    }

    @Test
    @DisplayName("Phase 496: the client's own reschedule → «ви перенесли запис на …» subject, «Ви перенесли запис» copy, REQUEST .ics")
    void should_sendSelfRescheduleReceipt_when_selfActionTrue() throws Exception {
        // Arrange
        MimeMessage message = stubRealMessage();
        Booking booking = icsBooking("Манікюр", ICS_START, BookingStatus.CONFIRMED);

        // Act
        icsService().sendBookingRescheduledClientEmail(ICS_CLIENT_EMAIL, booking, true);

        // Assert
        assertThat(message.getSubject()).isEqualTo(
                com.beautica.notification.ClientReceiptEmailExpectedCopy.selfRescheduleSubject("20 травня", "10:00"));
        assertThat(htmlOf(message))
                .contains(com.beautica.notification.ClientReceiptEmailExpectedCopy.SELF_RESCHEDULE_HEADING,
                        com.beautica.notification.ClientReceiptEmailExpectedCopy.SELF_RESCHEDULE_LEAD)
                .doesNotContain(com.beautica.notification.ClientReceiptEmailExpectedCopy.PROVIDER_RESCHEDULE_LEAD);
        assertThat(attachmentsOf(message)).singleElement().satisfies(part ->
                assertThat(part.getContentType()).containsIgnoringCase("method=REQUEST"));
    }

    @Test
    @DisplayName("Phase 496: a provider move keeps its subject and copy, now with a REQUEST .ics")
    void should_keepProviderCopyAndAttachIcs_when_selfActionFalse() throws Exception {
        // Arrange
        MimeMessage message = stubRealMessage();
        Booking booking = icsBooking("Манікюр", ICS_START, BookingStatus.CONFIRMED);

        // Act
        icsService().sendBookingRescheduledClientEmail(ICS_CLIENT_EMAIL, booking);

        // Assert
        assertThat(message.getSubject())
                .isEqualTo(com.beautica.notification.ClientReceiptEmailExpectedCopy.PROVIDER_RESCHEDULE_SUBJECT);
        assertThat(htmlOf(message)).contains(com.beautica.notification.ClientReceiptEmailExpectedCopy.PROVIDER_RESCHEDULE_LEAD)
                .doesNotContain(com.beautica.notification.ClientReceiptEmailExpectedCopy.SELF_RESCHEDULE_LEAD);
        assertThat(attachmentsOf(message)).hasSize(1);
    }

    @Test
    @DisplayName("Phase 496: a booking no longer CONFIRMED at drain time gets no REQUEST .ics (the e-mail still goes out)")
    void should_omitRequestIcs_when_bookingNoLongerConfirmed() throws Exception {
        // Arrange
        MimeMessage message = stubRealMessage();
        Booking booking = icsBooking("Манікюр", ICS_START, BookingStatus.CANCELLED);

        // Act
        icsService().sendBookingRescheduledClientEmail(ICS_CLIENT_EMAIL, booking);

        // Assert
        verify(mailSender).send(message);
        assertThat(attachmentsOf(message)).isEmpty();
    }

    @Test
    @DisplayName("Phase 496: the cancel receipt → «ви скасували запис …» subject, its template copy, CANCEL .ics, no note")
    void should_sendCancelReceiptWithCancelIcs_when_sendClientCancelReceiptEmailCalled() throws Exception {
        // Arrange
        MimeMessage message = stubRealMessage();
        Booking booking = icsBooking("Манікюр", ICS_START, BookingStatus.CANCELLED);
        lenient().when(booking.getClientCancellationNote()).thenReturn("SENTINEL-NOTE");
        lenient().when(booking.getClientComment()).thenReturn("SENTINEL-COMMENT");

        // Act
        icsService().sendClientCancelReceiptEmail(ICS_CLIENT_EMAIL, booking);

        // Assert
        assertThat(message.getSubject()).isEqualTo(
                com.beautica.notification.ClientReceiptEmailExpectedCopy.cancelReceiptSubject("20 травня", "10:00"));
        assertThat(message.getAllRecipients()).extracting(Object::toString).containsExactly(ICS_CLIENT_EMAIL);
        assertThat(htmlOf(message))
                .contains(com.beautica.notification.ClientReceiptEmailExpectedCopy.CANCEL_HEADING,
                        com.beautica.notification.ClientReceiptEmailExpectedCopy.CANCEL_LEAD,
                        "Манікюр", "Марія Левченко", "10:00, 20 травня 2026")
                .doesNotContain("SENTINEL-NOTE", "SENTINEL-COMMENT");
        List<jakarta.mail.Part> attachments = attachmentsOf(message);
        assertThat(attachments).singleElement().satisfies(part ->
                assertThat(part.getContentType()).containsIgnoringCase("method=CANCEL"));
        assertThat(icsText(attachments.get(0))).doesNotContain("SENTINEL");
    }

    // -------------------------------------------------------------------------
    // Phone-test fixes: cascade .ics CANCEL, independent-master subject, decline date
    // -------------------------------------------------------------------------

    private void sendCascade(EmailNotificationService target, String cascade, BookingVisit visit) {
        if (cascade.equals("salon-closed")) {
            target.sendSalonClosedEmail(ICS_CLIENT_EMAIL, visit);
        } else {
            target.sendMasterRemovedEmail(ICS_CLIENT_EMAIL, visit);
        }
    }

    @ParameterizedTest
    @CsvSource({"salon-closed,1", "salon-closed,2", "master-removed,1",
            "master-removed,2"})
    @DisplayName("salon closed / master removed attach one CANCEL .ics per booking, with the booking's UID")
    void should_attachOneCancelIcsPerBooking_when_cascadeCancels(String cascade, int services) throws Exception {
        // Arrange
        MimeMessage message = stubRealMessage();
        Booking lead = icsBooking("Манікюр", ICS_START, BookingStatus.DECLINED);
        List<Booking> items = new ArrayList<>(List.of(lead));
        if (services == 2) {
            items.add(icsBooking("Педикюр", ICS_START.plusMinutes(60), BookingStatus.DECLINED));
        }
        items.forEach(item -> lenient().when(item.getDurationMinutesAtBooking()).thenReturn(60));

        // Act
        sendCascade(icsService(), cascade, BookingVisit.of(lead, items));

        // Assert
        List<Part> attachments = attachmentsOf(message);
        assertThat(attachments).hasSize(services);
        for (int i = 0; i < services; i++) {
            assertThat(BookingIcsExpectedContent.lines(icsText(attachments.get(i)))).contains(
                    BookingIcsExpectedContent.METHOD_CANCEL,
                    BookingIcsExpectedContent.STATUS_CANCELLED,
                    BookingIcsExpectedContent.uidLine(items.get(i).getId()));
        }
    }

    @Test
    @DisplayName("a master with no salon gets the independent subject and copy")
    void should_useIndependentSubject_when_bookingHasNoSalon() throws Exception {
        MimeMessage message = stubRealMessage();
        Booking booking = icsBooking("Манікюр", ICS_START, BookingStatus.DECLINED);

        icsService().sendMasterRemovedEmail(ICS_CLIENT_EMAIL, BookingVisit.single(booking));

        assertThat(message.getSubject())
                .isEqualTo(EmailContentExpectedCopy.INDEPENDENT_REMOVED_SUBJECT);
        assertThat(EmailContentExpectedCopy.visible(htmlOf(message)))
                .contains(EmailContentExpectedCopy.INDEPENDENT_REMOVED_LAST_LINE);
    }

    @Test
    @DisplayName("a one-service decline e-mail shows the visit date and time")
    void should_showDate_when_declinedEmailSent() throws Exception {
        MimeMessage message = stubRealMessage();
        Booking booking = icsBooking("Манікюр", ICS_START, BookingStatus.DECLINED);

        icsService().sendBookingDeclinedEmail(ICS_CLIENT_EMAIL, booking);

        assertThat(EmailContentExpectedCopy.visible(htmlOf(message)))
                .contains(EmailContentExpectedCopy.DATE_ROW_LABEL, "10:00, 20 травня 2026");
    }

    @Test
    @DisplayName("the notifications-email code e-mail keeps the subject and says what the code confirms")
    void should_sendNotificationCopy_when_sendNotificationEmailCodeCalled() throws Exception {
        MimeMessage message = stubRealMessage();

        icsService().sendNotificationEmailCode(ICS_CLIENT_EMAIL, "836274");

        assertThat(message.getSubject()).isEqualTo("Код підтвердження Beautica");
        assertThat(EmailContentExpectedCopy.visible(htmlOf(message)))
                .contains("836274", EmailContentExpectedCopy.NOTIFICATION_CODE_BODY,
                        EmailContentExpectedCopy.NOTIFICATION_CODE_FOOTER);
    }

    @Test
    @DisplayName("one booking's .ics failing to build still sends the e-mail with the other booking's .ics")
    void should_sendEmailWithOtherIcs_when_oneIcsBuildThrows() throws Exception {
        // Arrange
        MimeMessage message = stubRealMessage();
        Booking lead = icsBooking("Манікюр", ICS_START, BookingStatus.DECLINED);
        Booking second = icsBooking("Педикюр", ICS_START.plusMinutes(60), BookingStatus.DECLINED);
        lenient().when(lead.getDurationMinutesAtBooking()).thenReturn(60);
        lenient().when(second.getDurationMinutesAtBooking()).thenReturn(60);
        when(lead.getUpdatedAt()).thenThrow(new IllegalStateException("boom"));

        // Act
        icsService().sendSalonClosedEmail(ICS_CLIENT_EMAIL, BookingVisit.of(lead, List.of(lead, second)));

        // Assert
        verify(mailSender).send(message);
        assertThat(attachmentsOf(message)).singleElement().satisfies(part ->
                assertThat(BookingIcsExpectedContent.lines(icsText(part)))
                        .contains(BookingIcsExpectedContent.uidLine(second.getId())));
    }
}
