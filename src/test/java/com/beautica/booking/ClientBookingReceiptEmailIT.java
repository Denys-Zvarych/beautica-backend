package com.beautica.booking;

import com.beautica.auth.Role;
import com.beautica.booking.dto.AppointmentItemRescheduleRequest;
import com.beautica.booking.dto.CancelBookingRequest;
import com.beautica.booking.dto.RescheduleBookingRequest;
import com.beautica.booking.dto.StatusUpdateRequest;
import com.beautica.booking.enums.CancellationReason;
import com.beautica.booking.service.AppointmentTransitionService;
import com.beautica.booking.service.BookingService;
import com.beautica.common.TimeZones;
import com.beautica.notification.BookingIcsExpectedContent;
import com.beautica.notification.ServiceLineExpectedCopy;
import com.beautica.notification.ClientReceiptEmailExpectedCopy;
import com.beautica.notification.EmailContentExpectedCopy;
import com.beautica.salon.service.SalonService;
import com.beautica.notification.service.BookingVisit;
import com.beautica.notification.service.EmailDeliveryException;
import com.beautica.notification.service.EmailNotificationService;
import com.beautica.notification.service.NotificationOutboxDrainWorker;
import com.beautica.notification.service.NotificationOutboxService;
import com.beautica.support.ClientIpHeaders;
import com.beautica.support.MimeMessageBodies;
import com.beautica.support.MutableTestClock;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.thymeleaf.spring6.SpringTemplateEngine;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 496 (NTF-49, NTF-50) — registered-client receipt e-mails and booking .ics, through the real services, the
 * real outbox drain and the real templates over a mocked SMTP transport. Every booking e-mail sent to the CLIENT is
 * rendered by a real {@link EmailNotificationService} (the context's bean is a mock — every client/master booking
 * method delegates to the real one), so subjects, recipients and the attached .ics are the production output.
 *
 * <p>Same {@code @TestPropertySource} + clock {@code @Import} as {@link RegisteredBookingReminderIT}, so the classes
 * share one cached context. The fixture master is the salon owner performing their own bookings (NTF-44: the
 * performing master is e-mailed, at {@code salon.ownerEmail()}).
 */
@TestPropertySource(properties = {"app.booking.sms.enabled=true", "app.booking.reminder-2h.enabled=true"})
@Import(GuestTwoHourReminderIT.ClockConfig.class)
@DisplayName("ClientBookingReceiptEmailIT — phase 496 client receipts + booking .ics")
class ClientBookingReceiptEmailIT extends AbstractWalkInBookingSmsIT {

    private static final Instant NOW = LocalDate.now(TimeZones.KYIV)
            .atTime(12, 0).atZone(TimeZones.KYIV).toInstant();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("uk"));
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    @Autowired private BookingService bookingService;
    @Autowired private SalonService salonService;
    @Autowired private AppointmentTransitionService appointmentTransitionService;
    @Autowired private NotificationOutboxDrainWorker drainWorker;
    @Autowired private NotificationOutboxService outboxService;
    @Autowired private SpringTemplateEngine templateEngine;
    @Autowired private MutableTestClock clock;
    @Autowired private PlatformTransactionManager transactionManager;

    @Value("${app.invite.from-email:noreply@beautica.app}")
    private String fromAddress;

    private final List<MimeMessage> sentMails = new CopyOnWriteArrayList<>();
    private SeededUser client;
    private EmailNotificationService realEmails;

    @BeforeEach
    void wireRealBookingEmailsAndClient() {
        clock.set(NOW);
        JavaMailSender mailSender = mock(JavaMailSender.class);
        Session session = Session.getInstance(new Properties());
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage(session));
        doAnswer(inv -> sentMails.add(inv.getArgument(0))).when(mailSender).send(any(MimeMessage.class));
        EmailNotificationService real = new EmailNotificationService(mailSender, templateEngine, fromAddress, null,
                clock);
        realEmails = real;
        doAnswer(delegatesTo(real)).when(emailNotificationService).sendBookingConfirmedEmail(anyString(), any());
        doAnswer(delegatesTo(real)).when(emailNotificationService).sendBookingDeclinedEmail(anyString(), any());
        doAnswer(delegatesTo(real)).when(emailNotificationService).sendVisitDeclinedEmail(anyString(), any());
        doAnswer(delegatesTo(real)).when(emailNotificationService).sendBookingRescheduledEmail(anyString(), any());
        doAnswer(delegatesTo(real)).when(emailNotificationService).sendBookingRescheduledClientEmail(anyString(), any());
        doAnswer(delegatesTo(real)).when(emailNotificationService)
                .sendBookingRescheduledClientEmail(anyString(), any(), anyBoolean());
        doAnswer(delegatesTo(real)).when(emailNotificationService)
                .sendClientCancelledEmail(anyString(), any(com.beautica.booking.entity.Booking.class));
        doAnswer(delegatesTo(real)).when(emailNotificationService)
                .sendClientCancelledEmail(anyString(), any(BookingVisit.class));
        doAnswer(delegatesTo(real)).when(emailNotificationService).sendClientCancelReceiptEmail(anyString(), any());
        doAnswer(delegatesTo(real)).when(emailNotificationService).sendSalonClosedEmail(anyString(), any());
        doAnswer(delegatesTo(real)).when(emailNotificationService).sendMasterRemovedEmail(anyString(), any());
        client = insertUser("CLIENT", null);
    }

    @AfterEach
    void restoreClock() {
        clock.set(NOW);
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("client reschedules → «ви перенесли запис» receipt + REQUEST .ics to the client, the existing e-mail "
            + "to the master, no SMS")
    void should_emailClientReceiptWithIcsRequest_when_clientReschedules() throws Exception {
        // Arrange
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        OffsetDateTime newStart = at(NOW.plus(Duration.ofDays(3)));

        // Act
        bookingService.rescheduleBooking(client.id(), Role.CLIENT, bookingId, new RescheduleBookingRequest(newStart, false));
        drainWorker.drain();

        // Assert
        MimeMessage receipt = onlyMailTo(client.email());
        assertThat(receipt.getSubject()).isEqualTo(
                ClientReceiptEmailExpectedCopy.selfRescheduleSubject(kyivDay(newStart), kyivTime(newStart)));
        assertThat(MimeMessageBodies.htmlBodyOf(receipt)).contains(ClientReceiptEmailExpectedCopy.SELF_RESCHEDULE_LEAD);
        String ics = onlyIcs(receipt, "REQUEST");
        assertThat(BookingIcsExpectedContent.lines(ics)).contains(BookingIcsExpectedContent.METHOD_REQUEST,
                BookingIcsExpectedContent.uidLine(bookingId), "DTSTART:" + utcStamp(newStart));
        assertThat(mailsTo(salon.ownerEmail())).as("the performing master's existing reschedule e-mail").hasSize(1);
        assertThat(sentTexts()).as("NTF-D04: never an SMS to a registered client").isEmpty();
    }

    @Test
    @DisplayName("provider reschedules → the client's existing e-mail now carries a REQUEST .ics")
    void should_attachIcsRequest_when_providerReschedules() throws Exception {
        // Arrange
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        OffsetDateTime newStart = at(NOW.plus(Duration.ofDays(3)));

        // Act
        bookingService.rescheduleBooking(salon.ownerId(), Role.SALON_OWNER, bookingId,
                new RescheduleBookingRequest(newStart, false));
        drainWorker.drain();

        // Assert
        MimeMessage mail = onlyMailTo(client.email());
        assertThat(mail.getSubject()).isEqualTo(ClientReceiptEmailExpectedCopy.PROVIDER_RESCHEDULE_SUBJECT);
        assertThat(MimeMessageBodies.htmlBodyOf(mail)).contains(ClientReceiptEmailExpectedCopy.PROVIDER_RESCHEDULE_LEAD);
        assertThat(BookingIcsExpectedContent.lines(onlyIcs(mail, "REQUEST")))
                .contains(BookingIcsExpectedContent.uidLine(bookingId), "DTSTART:" + utcStamp(newStart));
    }

    @Test
    @DisplayName("client cancels ONE service of a two-service visit → one receipt (CANCEL .ics) + one master e-mail; "
            + "the sibling stays CONFIRMED")
    void should_emailReceiptAndMaster_when_clientCancelsOneVisitItem() throws Exception {
        // Arrange
        UUID appointmentId = insertAppAppointment();
        OffsetDateTime first = at(NOW.plus(Duration.ofDays(2)));
        UUID firstItem = insertAppBooking(first, appointmentId);
        UUID secondItem = insertAppBooking(first.plusMinutes(30), appointmentId);

        // Act
        bookingService.cancelAppointmentItem(client.id(), appointmentId, firstItem, clientCancel());
        drainWorker.drain();

        // Assert
        MimeMessage receipt = onlyMailTo(client.email());
        assertThat(receipt.getSubject())
                .isEqualTo(ClientReceiptEmailExpectedCopy.cancelReceiptSubject(kyivDay(first), kyivTime(first)));
        assertThat(MimeMessageBodies.htmlBodyOf(receipt)).contains(ClientReceiptEmailExpectedCopy.CANCEL_LEAD);
        assertThat(BookingIcsExpectedContent.lines(onlyIcs(receipt, "CANCEL"))).contains(
                BookingIcsExpectedContent.METHOD_CANCEL, BookingIcsExpectedContent.STATUS_CANCELLED,
                BookingIcsExpectedContent.uidLine(firstItem));
        assertThat(onlyMailTo(salon.ownerEmail()).getSubject())
                .isEqualTo(ClientReceiptEmailExpectedCopy.MASTER_CANCEL_SUBJECT);
        assertThat(status(secondItem)).isEqualTo("CONFIRMED");
        assertThat(sentTexts()).isEmpty();
    }

    @Test
    @DisplayName("NTF-D11: client cancels both services → one receipt and one master e-mail PER booking")
    void should_sendOneEmailPerBooking_when_clientCancelsTwoItems() throws Exception {
        // Arrange
        UUID appointmentId = insertAppAppointment();
        OffsetDateTime first = at(NOW.plus(Duration.ofDays(2)));
        UUID firstItem = insertAppBooking(first, appointmentId);
        UUID secondItem = insertAppBooking(first.plusMinutes(30), appointmentId);

        // Act
        bookingService.cancelAppointmentItem(client.id(), appointmentId, firstItem, clientCancel());
        bookingService.cancelAppointmentItem(client.id(), appointmentId, secondItem, clientCancel());
        drainWorker.drain();

        // Assert
        List<MimeMessage> receipts = mailsTo(client.email());
        assertThat(receipts).hasSize(2);
        List<String> uids = new java.util.ArrayList<>();
        for (MimeMessage receipt : receipts) {
            uids.add(BookingIcsExpectedContent.property(onlyIcs(receipt, "CANCEL"), "UID").orElseThrow());
        }
        assertThat(uids).containsExactlyInAnyOrder(firstItem + "@beautica.app", secondItem + "@beautica.app");
        assertThat(mailsTo(salon.ownerEmail())).extracting(MimeMessage::getSubject)
                .containsExactly(ClientReceiptEmailExpectedCopy.MASTER_CANCEL_SUBJECT,
                        ClientReceiptEmailExpectedCopy.MASTER_CANCEL_SUBJECT);
    }

    @Test
    @DisplayName("provider declines → the client's decline e-mail carries a CANCEL .ics")
    void should_attachIcsCancel_when_providerDeclines() throws Exception {
        // Arrange
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);

        // Act
        bookingService.declineBooking(salon.ownerId(), bookingId,
                new StatusUpdateRequest(CancellationReason.PROVIDER_UNAVAILABLE, null));
        drainWorker.drain();

        // Assert
        MimeMessage mail = onlyMailTo(client.email());
        assertThat(mail.getSubject()).isEqualTo(ClientReceiptEmailExpectedCopy.DECLINED_SUBJECT);
        assertThat(BookingIcsExpectedContent.lines(onlyIcs(mail, "CANCEL"))).contains(
                BookingIcsExpectedContent.METHOD_CANCEL, BookingIcsExpectedContent.uidLine(bookingId));
    }

    @Test
    @DisplayName("booking confirmed → the confirmation e-mail carries the first REQUEST .ics (organizer = From)")
    void should_attachIcsRequest_when_bookingConfirmed() throws Exception {
        // Arrange
        OffsetDateTime start = at(NOW.plus(Duration.ofDays(2)));
        UUID bookingId = insertAppBooking(start, null);

        // Act
        enqueueConfirmed(bookingId);
        drainWorker.drain();

        // Assert
        MimeMessage mail = onlyMailTo(client.email());
        assertThat(mail.getSubject()).isEqualTo(ClientReceiptEmailExpectedCopy.CONFIRMED_SUBJECT);
        Part attachment = MimeMessageBodies.attachmentsOf(mail).get(0);
        assertThat(attachment.getFileName()).isEqualTo(BookingIcsExpectedContent.FILE_NAME);
        assertThat(BookingIcsExpectedContent.lines(MimeMessageBodies.textOf(attachment))).contains(
                BookingIcsExpectedContent.METHOD_REQUEST, BookingIcsExpectedContent.STATUS_CONFIRMED,
                BookingIcsExpectedContent.uidLine(bookingId), "DTSTART:" + utcStamp(start),
                BookingIcsExpectedContent.ORGANIZER_PREFIX + fromAddress);
    }

    @Test
    @DisplayName("guest cancels by link → the master e-mail as today, never a receipt (no account), no extra SMS")
    void should_sendNoReceipt_when_guestCancelsByLink() throws Exception {
        // Arrange
        SettledGuest guest = createGuestBookingSettled(tomorrowAtNoon());
        sentMails.clear();
        String token = guest.cancelUrl().substring(guest.cancelUrl().lastIndexOf('/') + 1);

        // Act
        ResponseEntity<String> resp = restTemplate.exchange("/api/v1/book/cancel/" + token, HttpMethod.POST,
                new HttpEntity<>(ipHeaders()), String.class);
        drainWorker.drain();

        // Assert
        assertThat(resp.getStatusCode().is2xxSuccessful()).as("guest cancel body=%s", resp.getBody()).isTrue();
        verify(emailNotificationService, never()).sendClientCancelReceiptEmail(anyString(), any());
        assertThat(sentMails).extracting(MimeMessage::getSubject)
                .containsExactly(ClientReceiptEmailExpectedCopy.MASTER_CANCEL_SUBJECT);
    }

    @Test
    @DisplayName("client deletes the account → future booking cancelled, master e-mailed as today, never a receipt")
    void should_sendNoReceipt_when_clientAccountDeleted() throws Exception {
        // Arrange
        insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        HttpHeaders headers = bearerHeaders(tokenFor(client.email()));

        // Act
        ResponseEntity<Void> resp = restTemplate.exchange("/api/v1/users/me", HttpMethod.DELETE,
                new HttpEntity<>(headers), Void.class);
        drainWorker.drain();

        // Assert
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(emailNotificationService, never()).sendClientCancelReceiptEmail(anyString(), any());
        assertThat(mailsTo(client.email())).isEmpty();
        assertThat(mailsTo(salon.ownerEmail())).extracting(MimeMessage::getSubject)
                .containsExactly(ClientReceiptEmailExpectedCopy.MASTER_CANCEL_SUBJECT);
    }

    @Test
    @DisplayName("confirmation .ics then a client reschedule → the receipt .ics keeps the UID and raises SEQUENCE")
    void should_keepSameUidAndRaiseSequence_when_confirmedThenRescheduled() throws Exception {
        // Arrange
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        enqueueConfirmed(bookingId);
        drainWorker.drain();
        String confirmation = onlyIcs(onlyMailTo(client.email()), "REQUEST");
        sentMails.clear();

        // Act
        bookingService.rescheduleBooking(client.id(), Role.CLIENT, bookingId,
                new RescheduleBookingRequest(at(NOW.plus(Duration.ofDays(3))), false));
        drainWorker.drain();

        // Assert
        String rescheduled = onlyIcs(onlyMailTo(client.email()), "REQUEST");
        assertThat(BookingIcsExpectedContent.property(rescheduled, "UID"))
                .isEqualTo(BookingIcsExpectedContent.property(confirmation, "UID"))
                .hasValue(bookingId + "@beautica.app");
        assertThat(BookingIcsExpectedContent.sequence(rescheduled))
                .isGreaterThan(BookingIcsExpectedContent.sequence(confirmation));
    }

    // ── QA additions (B496 audit) ─────────────────────────────────────────────

    @Test
    @DisplayName("client cancels a standalone booking (no visit) → one receipt with a CANCEL .ics + one master e-mail, "
            + "no SMS")
    void should_emailReceiptAndMaster_when_clientCancelsStandaloneBooking() throws Exception {
        // Arrange
        OffsetDateTime start = at(NOW.plus(Duration.ofDays(2)));
        UUID bookingId = insertAppBooking(start, null);

        // Act
        bookingService.cancelBooking(client.id(), bookingId, clientCancel());
        drainWorker.drain();

        // Assert
        MimeMessage receipt = onlyMailTo(client.email());
        assertThat(receipt.getSubject())
                .isEqualTo(ClientReceiptEmailExpectedCopy.cancelReceiptSubject(kyivDay(start), kyivTime(start)));
        assertThat(BookingIcsExpectedContent.lines(onlyIcs(receipt, "CANCEL"))).contains(
                BookingIcsExpectedContent.METHOD_CANCEL, BookingIcsExpectedContent.STATUS_CANCELLED,
                BookingIcsExpectedContent.uidLine(bookingId), "DTSTART:" + utcStamp(start));
        assertThat(onlyMailTo(salon.ownerEmail()).getSubject())
                .isEqualTo(ClientReceiptEmailExpectedCopy.MASTER_CANCEL_SUBJECT);
        assertThat(sentTexts()).as("NTF-D04: never an SMS to a registered client").isEmpty();
    }

    @Test
    @DisplayName("client account deactivated before the drain → master e-mailed, no receipt to the inactive account")
    void should_skipReceipt_when_clientDeactivatedBeforeDrain() throws Exception {
        // Arrange
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        bookingService.cancelBooking(client.id(), bookingId, clientCancel());
        jdbcTemplate.update("UPDATE users SET is_active = false WHERE id = ?", client.id());

        // Act
        drainWorker.drain();

        // Assert
        assertThat(mailsTo(client.email())).as("receipt only to the booking's own ACTIVE client").isEmpty();
        assertThat(onlyMailTo(salon.ownerEmail()).getSubject())
                .isEqualTo(ClientReceiptEmailExpectedCopy.MASTER_CANCEL_SUBJECT);
    }

    @Test
    @DisplayName("reschedule receipt then a cancel receipt → same UID, CANCEL SEQUENCE above the REQUEST one")
    void should_keepUidAndRaiseSequence_when_rescheduledThenCancelled() throws Exception {
        // Arrange — the reschedule is drained with updated_at one hour back, so the later cancel's wall-clock
        // @UpdateTimestamp is strictly later at second granularity (no same-second tie, deterministic)
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        bookingService.rescheduleBooking(client.id(), Role.CLIENT, bookingId,
                new RescheduleBookingRequest(at(NOW.plus(Duration.ofDays(3))), false));
        jdbcTemplate.update("UPDATE bookings SET updated_at = updated_at - interval '1 hour' WHERE id = ?", bookingId);
        drainWorker.drain();
        String request = onlyIcs(onlyMailTo(client.email()), "REQUEST");
        sentMails.clear();

        // Act
        bookingService.cancelBooking(client.id(), bookingId, clientCancel());
        drainWorker.drain();

        // Assert
        String cancel = onlyIcs(onlyMailTo(client.email()), "CANCEL");
        assertThat(BookingIcsExpectedContent.property(cancel, "UID"))
                .isEqualTo(BookingIcsExpectedContent.property(request, "UID"))
                .hasValue(bookingId + "@beautica.app");
        assertThat(BookingIcsExpectedContent.sequence(cancel))
                .as("CANCEL must outrank the REQUEST it removes")
                .isGreaterThan(BookingIcsExpectedContent.sequence(request));
    }

    @Test
    @DisplayName("client reschedules then cancels before the drain → only the cancel receipt reaches the client, "
            + "never a stale «ви перенесли» REQUEST")
    void should_sendOnlyCancelReceipt_when_clientCancelsBeforeRescheduleDrains() throws Exception {
        // Arrange
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        OffsetDateTime newStart = at(NOW.plus(Duration.ofDays(3)));
        bookingService.rescheduleBooking(client.id(), Role.CLIENT, bookingId,
                new RescheduleBookingRequest(newStart, false));
        bookingService.cancelBooking(client.id(), bookingId, clientCancel());

        // Act
        drainWorker.drain();

        // Assert
        MimeMessage only = onlyMailTo(client.email());
        assertThat(only.getSubject())
                .isEqualTo(ClientReceiptEmailExpectedCopy.cancelReceiptSubject(kyivDay(newStart), kyivTime(newStart)));
        assertThat(BookingIcsExpectedContent.lines(onlyIcs(only, "CANCEL")))
                .doesNotContain(BookingIcsExpectedContent.METHOD_REQUEST);
    }

    @Test
    @DisplayName("provider reschedules, client cancels before the drain → no client e-mail carries a REQUEST .ics")
    void should_attachNoRequestIcs_when_providerRescheduleDrainsAfterClientCancel() throws Exception {
        // Arrange
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        bookingService.rescheduleBooking(salon.ownerId(), Role.SALON_OWNER, bookingId,
                new RescheduleBookingRequest(at(NOW.plus(Duration.ofDays(3))), false));
        bookingService.cancelBooking(client.id(), bookingId, clientCancel());

        // Act
        drainWorker.drain();

        // Assert
        List<String> methods = new java.util.ArrayList<>();
        for (MimeMessage mail : mailsTo(client.email())) {
            for (Part part : MimeMessageBodies.attachmentsOf(mail)) {
                methods.add(BookingIcsExpectedContent.property(MimeMessageBodies.textOf(part), "METHOD").orElseThrow());
            }
        }
        assertThat(methods).as("a booking that left CONFIRMED before the drain gets no REQUEST")
                .containsExactly("CANCEL");
    }

    @Test
    @DisplayName("service / salon names with ; , and a line break are escaped in SUMMARY; attendee = the client")
    void should_escapeSummaryAndAddressAttendee_when_namesCarrySpecialCharacters() throws Exception {
        // Arrange
        jdbcTemplate.update("UPDATE service_definitions SET name = ? WHERE id = "
                        + "(SELECT service_def_id FROM master_services WHERE id = ?)",
                BookingIcsExpectedContent.HOSTILE_SERVICE_NAME, salon.masterServiceId());
        jdbcTemplate.update("UPDATE salons SET name = ? WHERE id = ?",
                BookingIcsExpectedContent.HOSTILE_SALON_NAME, salon.salonId());
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);

        // Act
        bookingService.cancelBooking(client.id(), bookingId, clientCancel());
        drainWorker.drain();

        // Assert
        String ics = onlyIcs(onlyMailTo(client.email()), "CANCEL");
        assertThat(ics.replace(BookingIcsExpectedContent.CRLF, "")).doesNotContain("\n").doesNotContain("\r");
        assertThat(BookingIcsExpectedContent.property(ics, "SUMMARY")).hasValue(
                BookingIcsExpectedContent.ESCAPED_HOSTILE_SERVICE_NAME + BookingIcsExpectedContent.SUMMARY_SEPARATOR
                        + MASTER_NAME + BookingIcsExpectedContent.SUMMARY_SEPARATOR
                        + BookingIcsExpectedContent.ESCAPED_HOSTILE_SALON_NAME);
        assertThat(BookingIcsExpectedContent.property(ics, "ATTENDEE")).hasValue("mailto:" + client.email());
        OffsetDateTime start = at(NOW.plus(Duration.ofDays(2)));
        DateTimeFormatter hhmm = DateTimeFormatter.ofPattern("HH:mm");
        assertThat(BookingIcsExpectedContent.property(ics, "DESCRIPTION")).hasValue(ServiceLineExpectedCopy.rangeText(
                start.format(hhmm), start.plusMinutes(30).format(hhmm),
                BookingIcsExpectedContent.ESCAPED_HOSTILE_SERVICE_NAME, ServiceLineExpectedCopy.DURATION_HALF_HOUR,
                ServiceLineExpectedCopy.PRICE_350));
    }

    // ── phase 499 (NTF-50): the .ics DESCRIPTION is the booking's service line ──

    @Test
    @DisplayName("confirmation .ics DESCRIPTION = «HH:mm–HH:mm name · 30 хв · 350 ₴» of the booking, no phone/note")
    void should_describeServiceLine_when_confirmationIcsAttached() throws Exception {
        // Arrange
        OffsetDateTime start = at(NOW.plus(Duration.ofDays(2)));
        UUID bookingId = insertAppBooking(start, null);

        // Act
        enqueueConfirmed(bookingId);
        drainWorker.drain();

        // Assert
        String ics = onlyIcs(onlyMailTo(client.email()), "REQUEST");
        assertThat(BookingIcsExpectedContent.property(ics, "DESCRIPTION"))
                .hasValue(expectedDescription(start, ServiceLineExpectedCopy.PRICE_350));
    }

    @Test
    @DisplayName("confirmation .ics DESCRIPTION shows the frozen price range «350–700 ₴» when the booking has a ceiling")
    void should_describeRangePrice_when_confirmedBookingHasPriceCeiling() throws Exception {
        // Arrange
        OffsetDateTime start = at(NOW.plus(Duration.ofDays(2)));
        UUID bookingId = insertAppBooking(start, null);
        jdbcTemplate.update("UPDATE bookings SET price_max_at_booking = 700.00 WHERE id = ?", bookingId);

        // Act
        enqueueConfirmed(bookingId);
        drainWorker.drain();

        // Assert
        String ics = onlyIcs(onlyMailTo(client.email()), "REQUEST");
        assertThat(BookingIcsExpectedContent.property(ics, "DESCRIPTION"))
                .hasValue(expectedDescription(start, ServiceLineExpectedCopy.RANGE_PRICE_350));
    }

    @Test
    @DisplayName("client reschedule .ics DESCRIPTION carries the NEW start–end of the moved booking")
    void should_describeNewTimes_when_clientReschedules() throws Exception {
        // Arrange
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        OffsetDateTime newStart = at(NOW.plus(Duration.ofDays(3)).plus(Duration.ofHours(2)));

        // Act
        bookingService.rescheduleBooking(client.id(), Role.CLIENT, bookingId, new RescheduleBookingRequest(newStart, false));
        drainWorker.drain();

        // Assert
        String ics = onlyIcs(onlyMailTo(client.email()), "REQUEST");
        assertThat(BookingIcsExpectedContent.property(ics, "DESCRIPTION"))
                .hasValue(expectedDescription(newStart, ServiceLineExpectedCopy.PRICE_350));
    }

    @Test
    @DisplayName("provider decline CANCEL .ics keeps the UID and the same DESCRIPTION as the booking line")
    void should_keepDescription_when_providerDeclinesCancelIcs() throws Exception {
        // Arrange
        OffsetDateTime start = at(NOW.plus(Duration.ofDays(2)));
        UUID bookingId = insertAppBooking(start, null);

        // Act
        bookingService.declineBooking(salon.ownerId(), bookingId,
                new StatusUpdateRequest(CancellationReason.PROVIDER_UNAVAILABLE, null));
        drainWorker.drain();

        // Assert
        String ics = onlyIcs(onlyMailTo(client.email()), "CANCEL");
        assertThat(BookingIcsExpectedContent.lines(ics)).contains(BookingIcsExpectedContent.uidLine(bookingId));
        assertThat(BookingIcsExpectedContent.property(ics, "DESCRIPTION"))
                .hasValue(expectedDescription(start, ServiceLineExpectedCopy.PRICE_350));
    }

    @Test
    @DisplayName("each service of a visit gets its own DESCRIPTION on its own CANCEL .ics (own time range)")
    void should_describeOwnLine_when_clientCancelsOneVisitItem() throws Exception {
        // Arrange
        UUID appointmentId = insertAppAppointment();
        OffsetDateTime first = at(NOW.plus(Duration.ofDays(2)));
        UUID firstItem = insertAppBooking(first, appointmentId);
        insertAppBooking(first.plusMinutes(30), appointmentId);

        // Act
        bookingService.cancelAppointmentItem(client.id(), appointmentId, firstItem, clientCancel());
        drainWorker.drain();

        // Assert
        String ics = onlyIcs(onlyMailTo(client.email()), "CANCEL");
        assertThat(BookingIcsExpectedContent.property(ics, "DESCRIPTION"))
                .hasValue(expectedDescription(first, ServiceLineExpectedCopy.PRICE_350));
    }

    @Test
    @DisplayName("guest cancels by link → no e-mail carries an .ics attachment (guests have no calendar invite)")
    void should_attachNoIcs_when_guestCancelsByLink() throws Exception {
        // Arrange
        SettledGuest guest = createGuestBookingSettled(tomorrowAtNoon());
        sentMails.clear();
        String token = guest.cancelUrl().substring(guest.cancelUrl().lastIndexOf('/') + 1);

        // Act
        restTemplate.exchange("/api/v1/book/cancel/" + token, HttpMethod.POST, new HttpEntity<>(ipHeaders()),
                String.class);
        drainWorker.drain();

        // Assert
        assertThat(sentMails).as("the master e-mail is still sent").isNotEmpty();
        for (MimeMessage mail : sentMails) {
            assertThat(MimeMessageBodies.attachmentsOf(mail)).as("attachments of %s", mail.getSubject()).isEmpty();
        }
    }

    // ── audit-fix cycle 1: one outbox row per recipient ─────────────────────────

    @Test
    @DisplayName("receipt send fails once → the master e-mail is sent exactly once; the receipt row alone retries "
            + "and is sent on the next drain")
    void should_sendMasterOnceAndRetryReceiptAlone_when_receiptSendFailsOnce() throws Exception {
        // Arrange
        OffsetDateTime start = at(NOW.plus(Duration.ofDays(2)));
        UUID bookingId = insertAppBooking(start, null);
        doThrow(new EmailDeliveryException("email/booking-cancelled-client", true))
                .doAnswer(delegatesTo(realEmails))
                .when(emailNotificationService).sendClientCancelReceiptEmail(anyString(), any());
        bookingService.cancelBooking(client.id(), bookingId, clientCancel());

        // Act
        drainWorker.drain();
        List<MimeMessage> afterFirstDrain = List.copyOf(sentMails);
        drainWorker.drain();

        // Assert
        assertThat(afterFirstDrain).as("first drain: only the master's e-mail, the receipt failed")
                .extracting(MimeMessage::getSubject).containsExactly(ClientReceiptEmailExpectedCopy.MASTER_CANCEL_SUBJECT);
        assertThat(onlyMailTo(salon.ownerEmail()).getSubject())
                .as("the master e-mail is never re-sent by the receipt's retry")
                .isEqualTo(ClientReceiptEmailExpectedCopy.MASTER_CANCEL_SUBJECT);
        assertThat(onlyMailTo(client.email()).getSubject())
                .isEqualTo(ClientReceiptEmailExpectedCopy.cancelReceiptSubject(kyivDay(start), kyivTime(start)));
        assertThat(jdbcTemplate.queryForList("SELECT status || ':' || attempts FROM notification_outbox "
                        + "WHERE aggregate_id = ? AND event_type IN ('CLIENT_CANCELLED', 'CLIENT_CANCEL_RECEIPT') "
                        + "ORDER BY event_type", String.class, bookingId))
                .as("CLIENT_CANCELLED SENT on its first attempt; CLIENT_CANCEL_RECEIPT SENT after one failed attempt")
                .containsExactly("SENT:0", "SENT:1");
    }

    @Test
    @DisplayName("self-reschedule receipt send fails once → the master's reschedule e-mail is sent exactly once; the "
            + "receipt row alone retries and is sent on the next drain")
    void should_sendMasterOnceAndRetryRescheduleReceiptAlone_when_receiptSendFailsOnce() throws Exception {
        // Arrange
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        OffsetDateTime newStart = at(NOW.plus(Duration.ofDays(3)));
        doThrow(new EmailDeliveryException("email/booking-rescheduled-client", true))
                .doAnswer(delegatesTo(realEmails))
                .when(emailNotificationService).sendBookingRescheduledClientEmail(anyString(), any(), anyBoolean());
        bookingService.rescheduleBooking(client.id(), Role.CLIENT, bookingId, new RescheduleBookingRequest(newStart, false));

        // Act
        drainWorker.drain();
        int clientMailsAfterFirstDrain = mailsTo(client.email()).size();
        drainWorker.drain();

        // Assert
        assertThat(clientMailsAfterFirstDrain).as("first drain: the receipt failed").isZero();
        assertThat(mailsTo(salon.ownerEmail())).as("the master e-mail is never re-sent by the receipt's retry")
                .hasSize(1);
        assertThat(onlyMailTo(client.email()).getSubject()).isEqualTo(
                ClientReceiptEmailExpectedCopy.selfRescheduleSubject(kyivDay(newStart), kyivTime(newStart)));
    }

    // ── QA addition: per-item CLIENT reschedule (BOOK-05, BOOK-14, NTF-49, NTF-D11) ──────────────

    @Test
    @DisplayName("client moves ONE service of a two-service visit → one «ви перенесли запис» receipt for that booking "
            + "(REQUEST .ics, same UID, raised SEQUENCE), nothing for the sibling, master e-mailed once")
    void should_emailOneReceiptForMovedItemOnly_when_clientReschedulesOneVisitItem() throws Exception {
        // Arrange
        UUID appointmentId = insertAppAppointment();
        OffsetDateTime first = at(NOW.plus(Duration.ofDays(2)));
        UUID firstItem = insertAppBooking(first, appointmentId);
        UUID secondItem = insertAppBooking(first.plusMinutes(30), appointmentId);
        enqueueConfirmed(firstItem);
        drainWorker.drain();
        // the visit confirmation carries one .ics per item — keep the moved item's
        String confirmation = null;
        for (Part part : MimeMessageBodies.attachmentsOf(onlyMailTo(client.email()))) {
            String candidate = MimeMessageBodies.textOf(part);
            if (BookingIcsExpectedContent.property(candidate, "UID").orElseThrow().equals(firstItem + "@beautica.app")) {
                confirmation = candidate;
            }
        }
        assertThat(confirmation).as("the confirmation carries the moved item's .ics").isNotNull();
        sentMails.clear();
        OffsetDateTime newStart = at(NOW.plus(Duration.ofDays(3)));

        // Act
        appointmentTransitionService.rescheduleAppointmentItem(client.id(), Role.CLIENT, appointmentId, firstItem,
                new AppointmentItemRescheduleRequest(newStart, false));
        drainWorker.drain();

        // Assert
        MimeMessage receipt = onlyMailTo(client.email());
        assertThat(receipt.getSubject()).isEqualTo(
                ClientReceiptEmailExpectedCopy.selfRescheduleSubject(kyivDay(newStart), kyivTime(newStart)));
        assertThat(MimeMessageBodies.htmlBodyOf(receipt)).contains(ClientReceiptEmailExpectedCopy.SELF_RESCHEDULE_LEAD);
        String ics = onlyIcs(receipt, "REQUEST");
        assertThat(BookingIcsExpectedContent.lines(ics)).contains(BookingIcsExpectedContent.METHOD_REQUEST,
                BookingIcsExpectedContent.uidLine(firstItem), "DTSTART:" + utcStamp(newStart));
        assertThat(BookingIcsExpectedContent.property(ics, "UID"))
                .isEqualTo(BookingIcsExpectedContent.property(confirmation, "UID"));
        assertThat(BookingIcsExpectedContent.sequence(ics))
                .as("the receipt REQUEST must outrank the confirmation it replaces")
                .isGreaterThan(BookingIcsExpectedContent.sequence(confirmation));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notification_outbox WHERE aggregate_id = ?",
                Integer.class, secondItem)).as("the unmoved sibling gets no outbox row").isZero();
        assertThat(status(secondItem)).isEqualTo("CONFIRMED");
        assertThat(mailsTo(salon.ownerEmail())).as("the performing master's reschedule e-mail, once").hasSize(1);
        assertThat(sentTexts()).as("NTF-D04: never an SMS to a registered client").isEmpty();
    }

    // ── B527 follow-up (NTF-67, NTF-D15): an attached LINK / walk-in create e-mails the client's receipt ──

    @Test
    @DisplayName("B527: a walk-in attached to a client with a confirmed email → after the drain ONE «Бронювання "
            + "підтверджено» e-mail + REQUEST .ics to the client, no SMS")
    void should_emailConfirmationWithIcs_when_walkInAttachedToClientWithConfirmedEmail() throws Exception {
        // Arrange
        givePhoneTo(client, E164_PHONE);
        OffsetDateTime start = tomorrowAtNoon();

        // Act
        UUID bookingId = firstItemOf(createWalkIn(start));
        drainWorker.drain();

        // Assert
        MimeMessage mail = onlyMailTo(client.email());
        assertThat(mail.getSubject()).isEqualTo(ClientReceiptEmailExpectedCopy.CONFIRMED_SUBJECT);
        assertThat(BookingIcsExpectedContent.lines(onlyIcs(mail, "REQUEST"))).contains(
                BookingIcsExpectedContent.uidLine(bookingId), "DTSTART:" + utcStamp(start),
                BookingIcsExpectedContent.STATUS_CONFIRMED);
        assertThat(sentTexts()).as("NTF-D04: an attached walk-in never texts the registered client").isEmpty();
    }

    @Test
    @DisplayName("B527: a LINK booking attached to a client with a confirmed email → after the drain ONE "
            + "«Бронювання підтверджено» e-mail + REQUEST .ics to the client")
    void should_emailConfirmationWithIcs_when_linkBookingAttachedToClientWithConfirmedEmail() throws Exception {
        // Arrange
        givePhoneTo(client, LINK_PHONE);
        OffsetDateTime start = tomorrowAtNoon();

        // Act
        ResponseEntity<String> resp = createGuestBooking(start);
        drainWorker.drain();

        // Assert
        assertThat(resp.getStatusCode()).as("link create body=%s", resp.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID bookingId = UUID.fromString(readJson(resp.getBody()).path("bookingId").asText());
        MimeMessage mail = onlyMailTo(client.email());
        assertThat(mail.getSubject()).isEqualTo(ClientReceiptEmailExpectedCopy.CONFIRMED_SUBJECT);
        assertThat(BookingIcsExpectedContent.lines(onlyIcs(mail, "REQUEST"))).contains(
                BookingIcsExpectedContent.uidLine(bookingId), "DTSTART:" + utcStamp(start));
    }

    @Test
    @DisplayName("B527: a two-service walk-in attached to a client → exactly ONE receipt row (keyed to the first item) "
            + "and exactly ONE confirmation e-mail, never one per service")
    void should_enqueueAndSendOneReceipt_when_attachedWalkInHasTwoServices() throws Exception {
        // Arrange
        givePhoneTo(client, E164_PHONE);
        UUID secondService = insertService(salon.masterId(), "SALON", salon.salonId());

        // Act
        ResponseEntity<String> resp = createWalkIn(tomorrowAtNoon(), List.of(salon.masterServiceId(), secondService));
        UUID firstItem = firstItemOf(resp);
        List<UUID> receiptRows = jdbcTemplate.queryForList(
                "SELECT aggregate_id FROM notification_outbox WHERE event_type = 'STATUS_CHANGED'", UUID.class);
        drainWorker.drain();

        // Assert
        assertThat(readJson(resp.getBody()).path("data").path("items")).as("precondition: a two-item visit")
                .hasSize(2);
        assertThat(receiptRows).as("one row per visit, keyed to its first item").containsExactly(firstItem);
        assertThat(mailsTo(client.email())).extracting(MimeMessage::getSubject)
                .as("one confirmation for the whole visit")
                .containsExactly(ClientReceiptEmailExpectedCopy.CONFIRMED_SUBJECT);
    }

    @Test
    @DisplayName("salon closed → after the drain the client gets the salon-closed e-mail with a CANCEL .ics on the "
            + "confirmation's UID")
    void should_cancelConfirmationEvent_when_salonClosed() throws Exception {
        // Arrange
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        String confirmationUid = confirmAndTakeUid(bookingId);
        authenticate(salon.ownerEmail(), Role.SALON_OWNER);

        // Act
        salonService.deactivateSalon(salon.ownerId(), salon.salonId());
        drainWorker.drain();

        // Assert
        MimeMessage mail = onlyMailTo(client.email());
        assertThat(mail.getSubject()).isEqualTo(EmailContentExpectedCopy.SALON_CLOSED_SUBJECT);
        assertThat(BookingIcsExpectedContent.lines(onlyIcs(mail, "CANCEL"))).contains(
                BookingIcsExpectedContent.METHOD_CANCEL, confirmationUid);
    }

    @Test
    @DisplayName("owner removes a salon master → the client e-mail keeps the salon text and cancels the "
            + "confirmation's calendar event")
    void should_keepSalonTextAndCancelEvent_when_ownerRemovesSalonMaster() throws Exception {
        // Arrange
        SeededUser masterUser = insertUser("SALON_MASTER", salon.salonId());
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, is_active, created_at, "
                + "updated_at) VALUES (?, ?, ?, 'SALON_MASTER', true, NOW(), NOW())",
                masterId, masterUser.id(), salon.salonId());
        UUID masterServiceId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, "
                + "updated_at) SELECT ?, ?, service_def_id, true, NOW(), NOW() FROM master_services WHERE id = ?",
                masterServiceId, masterId, salon.masterServiceId());
        UUID bookingId = insertAppBooking(masterId, masterServiceId, at(NOW.plus(Duration.ofDays(2))), null);
        String confirmationUid = confirmAndTakeUid(bookingId);
        authenticate(salon.ownerEmail(), Role.SALON_OWNER);

        // Act
        salonService.removeMaster(salon.ownerId(), salon.salonId(), masterId);
        drainWorker.drain();

        // Assert
        MimeMessage mail = onlyMailTo(client.email());
        assertThat(mail.getSubject()).isEqualTo(EmailContentExpectedCopy.SALON_MASTER_REMOVED_SUBJECT);
        assertThat(EmailContentExpectedCopy.visible(MimeMessageBodies.htmlBodyOf(mail)))
                .contains(EmailContentExpectedCopy.SALON_MASTER_REMOVED_BODY,
                        EmailContentExpectedCopy.SALON_MASTER_REMOVED_LAST_LINE)
                .doesNotContain(EmailContentExpectedCopy.INDEPENDENT_REMOVED_TITLE);
        assertThat(BookingIcsExpectedContent.lines(onlyIcs(mail, "CANCEL"))).contains(
                BookingIcsExpectedContent.METHOD_CANCEL, confirmationUid);
    }

    @Test
    @DisplayName("a salon admin moves the booking → the client reads the neutral «перенесено» text")
    void should_useNeutralText_when_salonAdminReschedules() throws Exception {
        // Arrange
        UUID bookingId = insertAppBooking(at(NOW.plus(Duration.ofDays(2))), null);
        SeededUser admin = insertUser("SALON_ADMIN", salon.salonId());
        authenticate(admin.email(), Role.SALON_ADMIN);

        // Act
        bookingService.rescheduleBooking(admin.id(), Role.SALON_ADMIN, bookingId,
                new RescheduleBookingRequest(at(NOW.plus(Duration.ofDays(3))), false));
        drainWorker.drain();

        // Assert
        String html = EmailContentExpectedCopy.visible(MimeMessageBodies.htmlBodyOf(onlyMailTo(client.email())));
        assertThat(html).contains(ClientReceiptEmailExpectedCopy.PROVIDER_RESCHEDULE_LEAD)
                .doesNotContain("майстер переніс", "виконавець");
    }

    @Test
    @DisplayName("a salon admin cancels the booking → neutral «скасовано» text and the visit date and time")
    void should_useNeutralTextAndShowDate_when_salonAdminDeclines() throws Exception {
        // Arrange
        OffsetDateTime start = at(NOW.plus(Duration.ofDays(2)));
        UUID bookingId = insertAppBooking(start, null);
        SeededUser admin = insertUser("SALON_ADMIN", salon.salonId());
        authenticate(admin.email(), Role.SALON_ADMIN);

        // Act
        bookingService.declineBooking(admin.id(), bookingId,
                new StatusUpdateRequest(CancellationReason.PROVIDER_UNAVAILABLE, null));
        drainWorker.drain();

        // Assert
        String html = EmailContentExpectedCopy.visible(MimeMessageBodies.htmlBodyOf(onlyMailTo(client.email())));
        assertThat(html).contains(EmailContentExpectedCopy.PROVIDER_CANCEL_LEAD,
                        EmailContentExpectedCopy.DATE_ROW_LABEL, kyivDateTime(start))
                .doesNotContain("виконавець");
    }

    // ── fixtures ──────────────────────────────────────────────────────────────

    /** Sends the real confirmation, returns the UID line of its .ics and forgets the sent mail. */
    private String confirmAndTakeUid(UUID bookingId) throws Exception {
        enqueueConfirmed(bookingId);
        drainWorker.drain();
        String uid = BookingIcsExpectedContent.lines(onlyIcs(onlyMailTo(client.email()), "REQUEST")).stream()
                .filter(line -> line.startsWith("UID:")).findFirst().orElseThrow();
        assertThat(uid).isEqualTo(BookingIcsExpectedContent.uidLine(bookingId));
        sentMails.clear();
        return uid;
    }

    /** The services under test read the actor's role from the SecurityContext the HTTP filter would set. */
    private void authenticate(String email, Role role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                email, null, List.of(new SimpleGrantedAuthority("ROLE_" + role.name()))));
    }

    private static String kyivDateTime(OffsetDateTime t) {
        return t.atZoneSameInstant(TimeZones.KYIV)
                .format(DateTimeFormatter.ofPattern("HH:mm, d MMMM yyyy", Locale.forLanguageTag("uk")));
    }

    /** Makes {@code user} the CLIENT account that owns {@code e164} as its VERIFIED phone (the B527 attach key). */
    private void givePhoneTo(SeededUser user, String e164) {
        jdbcTemplate.update("UPDATE users SET phone_number = ?, phone_verified_at = NOW() WHERE id = ?", e164,
                user.id());
    }

    /** The first item's booking id of a walk-in create response, after asserting it was created. */
    private UUID firstItemOf(ResponseEntity<String> resp) {
        assertThat(resp.getStatusCode()).as("walk-in create body=%s", resp.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(readJson(resp.getBody()).path("data").path("items").get(0).path("bookingId").asText());
    }

    private static CancelBookingRequest clientCancel() {
        return new CancelBookingRequest(CancellationReason.CLIENT_CANCELLED, null);
    }

    /** The CONFIRMED status-change row a create writes (BookingService), enqueued through the real outbox service. */
    private void enqueueConfirmed(UUID bookingId) {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> outboxService.enqueueStatusChanged(bookingId));
    }

    /**
     * A CONFIRMED 30-min APP booking of {@link #client} with the fixture salon master; created/updated two days before
     * {@link #NOW}, so every later write raises {@code updated_at} (the .ics SEQUENCE source).
     */
    private UUID insertAppBooking(OffsetDateTime startsAt, UUID appointmentId) {
        return insertAppBooking(salon.masterId(), salon.masterServiceId(), startsAt, appointmentId);
    }

    private UUID insertAppBooking(UUID masterId, UUID masterServiceId, OffsetDateTime startsAt, UUID appointmentId) {
        UUID bookingId = UUID.randomUUID();
        OffsetDateTime created = OffsetDateTime.ofInstant(NOW.minus(Duration.ofDays(2)), ZoneOffset.UTC);
        jdbcTemplate.update("INSERT INTO bookings (id, master_id, master_service_id, salon_id, client_id, status, "
                        + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, buffer_minutes_at_booking, "
                        + "booking_source, appointment_id, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'CONFIRMED', ?, ?, 350.00, 30, 0, 'APP', ?, ?, ?)",
                bookingId, masterId, masterServiceId, salon.salonId(), client.id(), startsAt,
                startsAt.plusMinutes(30), appointmentId, created, created);
        return bookingId;
    }

    /** A CONFIRMED APP visit header for {@link #client}; items attach through {@code bookings.appointment_id}. */
    private UUID insertAppAppointment() {
        UUID appointmentId = UUID.randomUUID();
        OffsetDateTime created = OffsetDateTime.ofInstant(NOW.minus(Duration.ofDays(2)), ZoneOffset.UTC);
        jdbcTemplate.update("INSERT INTO appointments (id, client_id, salon_id, status, booking_source, created_at, "
                + "updated_at) VALUES (?, ?, ?, 'CONFIRMED', 'APP', ?, ?)",
                appointmentId, client.id(), salon.salonId(), created, created);
        return appointmentId;
    }

    /** The expected .ics DESCRIPTION of a 30-min booking of the fixture service starting at {@code start} (Kyiv). */
    private String expectedDescription(OffsetDateTime start, String price) {
        String name = jdbcTemplate.queryForObject("SELECT sd.name FROM service_definitions sd "
                + "JOIN master_services ms ON ms.service_def_id = sd.id WHERE ms.id = ?", String.class,
                salon.masterServiceId());
        return ServiceLineExpectedCopy.rangeText(kyivTime(start), kyivTime(start.plusMinutes(30)), name,
                ServiceLineExpectedCopy.DURATION_HALF_HOUR, price);
    }

    private String status(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, bookingId);
    }

    private List<MimeMessage> mailsTo(String email) {
        return sentMails.stream().filter(m -> recipients(m).contains(email)).toList();
    }

    private MimeMessage onlyMailTo(String email) {
        List<MimeMessage> mails = mailsTo(email);
        assertThat(mails).as("exactly one e-mail to %s", email).hasSize(1);
        return mails.get(0);
    }

    private static List<String> recipients(MimeMessage mail) {
        try {
            return java.util.Arrays.stream(mail.getAllRecipients()).map(Object::toString).toList();
        } catch (jakarta.mail.MessagingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The mail's single .ics, after asserting its Content-Type carries {@code method}. */
    private static String onlyIcs(MimeMessage mail, String method) throws Exception {
        List<Part> attachments = MimeMessageBodies.attachmentsOf(mail);
        assertThat(attachments).as("exactly one .ics").hasSize(1);
        assertThat(attachments.get(0).getContentType())
                .startsWith(BookingIcsExpectedContent.CONTENT_TYPE_PREFIX)
                .containsIgnoringCase("method=" + method);
        return MimeMessageBodies.textOf(attachments.get(0));
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atZone(TimeZones.KYIV).toOffsetDateTime();
    }

    private static String kyivDay(OffsetDateTime t) {
        return t.atZoneSameInstant(TimeZones.KYIV).format(DAY);
    }

    private static String kyivTime(OffsetDateTime t) {
        return t.atZoneSameInstant(TimeZones.KYIV).format(HH_MM);
    }

    private static String utcStamp(OffsetDateTime t) {
        return DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").format(t.withOffsetSameInstant(ZoneOffset.UTC));
    }

    private static HttpHeaders ipHeaders() {
        HttpHeaders headers = new HttpHeaders();
        ClientIpHeaders.set(headers, PublicBookingPageFixtures.randomIp());
        return headers;
    }
}
