package com.beautica.notification.service;

import com.beautica.booking.domain.GuestVisitAddress;
import com.beautica.booking.entity.Booking;
import com.beautica.common.util.SchemeGuard;
import com.beautica.booking.enums.BookingStatus;
import com.beautica.master.entity.Master;
import com.beautica.notification.email.ServiceLine;
import com.beautica.notification.email.ServiceLines;
import com.beautica.notification.ics.BookingIcs;
import com.beautica.notification.ics.IcsAttachment;
import com.beautica.notification.ics.IcsMethod;
import com.beautica.notification.mail.BrevoPermanentMailException;
import com.beautica.notification.mail.MailSendFailures;
import com.beautica.notification.mail.MailTransportProperties;
import com.beautica.user.User;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.lang.Nullable;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;

import java.io.IOException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Sends transactional emails for booking lifecycle events and master invitations.
 *
 * This service is intentionally synchronous — it is called from
 * {@link NotificationOutboxDrainWorker} which owns the async/retry boundary.
 * No {@code @Async} here.
 */
@Slf4j
@Service
public class EmailNotificationService {

    private static final ZoneId KYIV = ZoneId.of("Europe/Kyiv");
    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("HH:mm, d MMMM yyyy", Locale.forLanguageTag("uk"));
    /** Visit end time in the «(до HH:mm)» suffix — same Kyiv zone as {@link #DATE_FMT}. */
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    /** Phase 496 — the day in the receipt subjects, «20 травня» (Kyiv). */
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("uk"));
    private static final String LOGO_CID = "beauticaLogo";
    /** Template variable for the header logo {@code src} (Phase 374, D4). */
    static final String LOGO_SRC_VARIABLE = "logoSrc";
    private static final String LOGO_CID_SRC = "cid:" + LOGO_CID;

    /**
     * Logo bytes are read from the classpath exactly once at class load. A {@link ClassPathResource}
     * re-opens (and re-reads) the underlying stream on every {@code addInline} send, so the PNG was
     * being re-read per email. We cache the immutable byte[] and wrap a fresh {@link ByteArrayResource}
     * per attach: {@code MimeMessageHelper.addInline} only calls {@code getInputStream()} (read-only,
     * returns a new {@code ByteArrayInputStream} each time) — it never mutates the shared array.
     *
     * <p>Load failure is non-fatal: a missing/unreadable logo must never crash application boot
     * (a static-init throw becomes {@code ExceptionInInitializerError}) nor fail an email send.
     * On failure this stays {@code null}, a warning is logged once, and the send path skips
     * {@code addInline} — the email still goes out, just without the inline logo.
     */
    private static final byte[] LOGO_BYTES = loadLogoBytes();

    private static byte[] loadLogoBytes() {
        try {
            return new ClassPathResource("static/email/beautica-logo.png").getContentAsByteArray();
        } catch (IOException e) {
            // Graceful degradation: log once, send emails without the logo rather than crash boot.
            log.warn("Email logo not readable from classpath (static/email/beautica-logo.png); "
                    + "emails will be sent without the inline logo. exception={}", e.getClass().getSimpleName());
            return null;
        }
    }

    /** Fresh wrapper around the cached bytes per attach — JavaMail does not mutate the resource. */
    private static Resource logoResource() {
        return new ByteArrayResource(LOGO_BYTES) {
            @Override
            public String getFilename() {
                // MimeMessageHelper infers the inline part's content type from the filename extension.
                return "beautica-logo.png";
            }
        };
    }

    /** Attaches the inline logo when available; silently skips it when the logo failed to load. */
    private static void addLogoInline(MimeMessageHelper helper) throws MessagingException {
        if (LOGO_BYTES != null) {
            helper.addInline(LOGO_CID, logoResource());
        }
    }

    private final JavaMailSender mailSender;
    private final SpringTemplateEngine templateEngine;
    private final String fromAddress;
    /** {@code null} = inline CID logo (SMTP, unchanged); otherwise the hosted https logo URL (Brevo API, D4). */
    private final String hostedLogoUrl;
    /** Phase 496 — the .ics {@code DTSTAMP} source. */
    private final Clock clock;

    /** Inline CID logo — the pre-Phase-374 behaviour, kept for direct construction in tests. */
    public EmailNotificationService(
            JavaMailSender mailSender,
            SpringTemplateEngine templateEngine,
            String fromAddress
    ) {
        this(mailSender, templateEngine, fromAddress, null);
    }

    /** Direct construction (tests): the .ics {@code DTSTAMP} reads the system UTC clock. */
    public EmailNotificationService(
            JavaMailSender mailSender,
            SpringTemplateEngine templateEngine,
            String fromAddress,
            MailTransportProperties mailProperties
    ) {
        this(mailSender, templateEngine, fromAddress, mailProperties, Clock.systemUTC());
    }

    // Explicit constructor — @RequiredArgsConstructor cannot bind @Value defaults.
    @Autowired
    public EmailNotificationService(
            JavaMailSender mailSender,
            SpringTemplateEngine templateEngine,
            @Value("${app.invite.from-email:noreply@beautica.app}") String fromAddress,
            MailTransportProperties mailProperties,
            Clock clock
    ) {
        this.mailSender = mailSender;
        this.templateEngine = templateEngine;
        this.fromAddress = fromAddress;
        this.hostedLogoUrl = mailProperties != null && mailProperties.hostedLogo() ? mailProperties.logoUrl() : null;
        this.clock = clock;
    }

    /** {@code src} of the header logo: the hosted URL when configured, else {@code cid:beauticaLogo}. */
    private String logoSrc() {
        return hostedLogoUrl != null ? hostedLogoUrl : LOGO_CID_SRC;
    }

    /** Inline CID part only when no hosted logo is configured (the Brevo API cannot carry CID parts). */
    private void addLogo(MimeMessageHelper helper) throws MessagingException {
        if (hostedLogoUrl == null) {
            addLogoInline(helper);
        }
    }

    /**
     * Sends the PROVIDER the "new booking" e-mail — for a whole multi-service visit, not just its
     * lead service.
     *
     * <p>Takes a {@link BookingVisit} because exactly ONE {@code NEW_BOOKING} outbox row is
     * enqueued per visit; {@code serviceLines} carries every chained service in visit order and the
     * template loops over it. A single-service booking arrives as
     * {@link BookingVisit#single(Booking)}, so {@code serviceLines} is a one-element list,
     * {@code serviceLabel} is the singular «Послуга» and {@code visitHeader} is {@code null}
     * (its row is suppressed).
     */
    public void sendNewBookingEmail(String to, BookingVisit visit) {
        if (lacksRecipient(to, "sendNewBookingEmail")) {
            return;
        }
        Booking booking = visit.lead();
        var ctx = new Context();
        ctx.setVariable("masterName", masterDisplayName(booking));
        ctx.setVariable("clientName", resolveClientName(booking));
        applyVisitVariables(ctx, visit);
        send(to, "Нове бронювання", "email/new-booking", ctx);
    }

    public void sendBookingRescheduledEmail(String to, Booking booking) {
        if (lacksRecipient(to, "sendBookingRescheduledEmail")) {
            return;
        }
        var ctx = new Context();
        ctx.setVariable("masterName", masterDisplayName(booking));
        ctx.setVariable("clientName", fullName(booking.getClient()));
        ctx.setVariable("serviceLine", ServiceLines.of(booking));
        ctx.setVariable("startsAt", formatStartsAt(booking));
        send(to, "Бронювання перенесено", "email/booking-rescheduled-provider", ctx);
    }

    /**
     * Phase 431 — tells the booking's PERFORMING MASTER that the salon side (owner / admin) moved
     * their booking to a new time. Same variables as {@link #sendBookingRescheduledEmail}, but its own
     * template, because that one's copy says the CLIENT moved it. {@code clientName} resolves a guest
     * or walk-in by name only — the guest phone is never put into a master-facing context. No note.
     */
    public void sendBookingRescheduledBySalonEmail(String to, Booking booking) {
        if (lacksRecipient(to, "sendBookingRescheduledBySalonEmail")) {
            return;
        }
        var ctx = new Context();
        ctx.setVariable("masterName", masterDisplayName(booking));
        ctx.setVariable("clientName", resolveClientName(booking));
        ctx.setVariable("serviceLine", ServiceLines.of(booking));
        ctx.setVariable("startsAt", formatStartsAt(booking));
        send(to, "Салон переніс бронювання", "email/booking-rescheduled-by-salon-provider", ctx);
    }

    /**
     * Phase 431 — tells the booking's PERFORMING MASTER that the salon side (owner / admin) cancelled
     * their booking, or their whole visit (one e-mail per visit, naming every service through the
     * shared visit variables). The master-facing twin of {@link #sendClientCancelledEmail} with
     * "cancelled by the salon" copy. {@code clientName} resolves a guest or walk-in by name only — the
     * guest phone is never put into a master-facing context — and no note of any kind is read.
     */
    public void sendBookingDeclinedBySalonEmail(String to, BookingVisit visit) {
        if (lacksRecipient(to, "sendBookingDeclinedBySalonEmail")) {
            return;
        }
        Booking booking = visit.lead();
        var ctx = new Context();
        ctx.setVariable("masterName", masterDisplayName(booking));
        ctx.setVariable("clientName", resolveClientName(booking));
        applyVisitVariables(ctx, visit);
        send(to, "Салон скасував бронювання", "email/booking-declined-by-salon-provider", ctx);
    }

    /**
     * Phase 491 — tells the REQUESTER that an admin approved or rejected their category request or
     * service-type suggestion (NTF-35). One template, approve and reject branches (D4). The reason is
     * rendered only on a reject with a non-blank reason, through {@code th:text} (HTML-escaped); the
     * name is CR/LF-stripped before it enters the subject header.
     *
     * @param reasonOrNull the admin's reason; ignored on an approve, omitted when blank
     */
    public void sendRequestDecisionEmail(String to, RequestKind kind, boolean approved, String name,
                                         @Nullable String reasonOrNull) {
        if (lacksRecipient(to, "sendRequestDecisionEmail")) {
            return;
        }
        String subjectName = name.replaceAll("[\r\n]", "");
        boolean category = kind == RequestKind.CATEGORY_REQUEST;
        String reason = !approved && reasonOrNull != null && !reasonOrNull.isBlank() ? reasonOrNull : null;
        var ctx = new Context();
        ctx.setVariable("approved", approved);
        ctx.setVariable("category", category);
        ctx.setVariable("name", name);
        ctx.setVariable("reason", reason);
        send(to, requestDecisionSubject(category, approved, subjectName), "email/request-decision", ctx);
    }

    private static String requestDecisionSubject(boolean category, boolean approved, String name) {
        String verdict = approved ? "схвалено" : "відхилено";
        return category
                ? "Beautica: ваш запит на категорію «" + name + "» " + verdict
                : "Beautica: вашу пропозицію послуги «" + name + "» " + verdict;
    }

    /**
     * Client-facing twin of {@link #sendBookingRescheduledEmail} (Phase 27.3) — sent when a
     * PROVIDER moves a booking, mirroring that method's structure/variables exactly, re-addressed
     * to the client with client-appropriate copy.
     */
    public void sendBookingRescheduledClientEmail(String to, Booking booking) {
        if (lacksRecipient(to, "sendBookingRescheduledClientEmail")) {
            return;
        }
        sendBookingRescheduledClientEmail(to, booking, false);
    }

    /**
     * Phase 496 — {@link #sendBookingRescheduledClientEmail(String, Booking)} for either actor. {@code selfAction}
     * marks the client's own move (NTF-49 receipt): «Ви перенесли запис» copy and the subject
     * «Beautica: ви перенесли запис на {d MMMM} о {HH:mm}»; {@code false} is the provider-move e-mail, unchanged
     * except for the .ics. Both carry a REQUEST .ics while the booking is still {@code CONFIRMED} (NTF-50).
     */
    public void sendBookingRescheduledClientEmail(String to, Booking booking, boolean selfAction) {
        if (lacksRecipient(to, "sendBookingRescheduledClientEmail")) {
            return;
        }
        var ctx = new Context();
        ctx.setVariable("masterName", masterDisplayName(booking));
        ctx.setVariable("clientName", fullName(booking.getClient()));
        ctx.setVariable("serviceLine", ServiceLines.of(booking));
        ctx.setVariable("startsAt", formatStartsAt(booking));
        ctx.setVariable("selfAction", selfAction);
        String subject = selfAction
                ? "Beautica: ви перенесли запис на " + receiptDateTime(booking.getStartsAt())
                : "Бронювання перенесено";
        send(to, subject, "email/booking-rescheduled-client", ctx, requestIcs(List.of(booking)));
    }

    /**
     * Phase 496 (NTF-49) — the registered client's receipt for cancelling ONE booking in the app (NTF-D11): subject
     * «Beautica: ви скасували запис {d MMMM} о {HH:mm}», template {@code email/booking-cancelled-client}, and a CANCEL
     * .ics that removes the event the confirmation .ics created. No note is read (NTF-03).
     */
    public void sendClientCancelReceiptEmail(String to, Booking booking) {
        if (lacksRecipient(to, "sendClientCancelReceiptEmail")) {
            return;
        }
        var ctx = new Context();
        ctx.setVariable("clientName", fullName(booking.getClient()));
        ctx.setVariable("serviceLine", ServiceLines.of(booking));
        ctx.setVariable("masterName", masterDisplayName(booking));
        ctx.setVariable("salonName", booking.getSalon() == null ? null : booking.getSalon().getName());
        ctx.setVariable("startsAt", formatStartsAt(booking));
        send(to, "Beautica: ви скасували запис " + receiptDateTime(booking.getStartsAt()),
                "email/booking-cancelled-client", ctx, icsFor(List.of(booking), IcsMethod.CANCEL));
    }

    /** «20 травня о 10:00» (Kyiv) — the date/time part of the receipt subjects. */
    static String receiptDateTime(OffsetDateTime startsAt) {
        var kyiv = startsAt.atZoneSameInstant(KYIV);
        return kyiv.format(DAY_FMT) + " о " + kyiv.format(TIME_FMT);
    }

    /**
     * Sends the CLIENT the "booking confirmed" e-mail — the client-facing twin of
     * {@link #sendNewBookingEmail(String, BookingVisit)}, and visit-aware for the same reason and
     * with the same single-service guarantee.
     */
    public void sendBookingConfirmedEmail(String to, BookingVisit visit) {
        if (lacksRecipient(to, "sendBookingConfirmedEmail")) {
            return;
        }
        var ctx = new Context();
        ctx.setVariable("clientName", fullName(visit.lead().getClient()));
        applyVisitVariables(ctx, visit);
        // Phase 496 (NTF-50, D1): the first REQUEST — one event per booking of the visit (each its own UID).
        send(to, "Бронювання підтверджено", "email/booking-confirmed", ctx, requestIcs(visit.items()));
    }

    /**
     * Phase 494 (NTF-47) — a registered client's reminder e-mail for ONE booking (NTF-D11): «завтра» copy for
     * {@link ReminderKind#H24}, «сьогодні» for {@link ReminderKind#H2}, both with the Kyiv start time in the subject.
     * The body names the service, the master (and salon), the Kyiv date/time and the visit address; every value is
     * rendered with {@code th:text} (escaped). No booking note is read or passed (NTF-03).
     *
     * @param to      the client's e-mail (CR/LF stripped by the shared {@code send} helper)
     * @param booking the reminded booking, loaded with client, master + user, salon and service definition
     * @param kind    which reminder
     */
    public void sendBookingReminderEmail(String to, Booking booking, ReminderKind kind) {
        if (lacksRecipient(to, "sendBookingReminderEmail")) {
            return;
        }
        boolean dayBefore = kind == ReminderKind.H24;
        String address = GuestVisitAddress.of(booking);
        var ctx = new Context();
        ctx.setVariable("clientName", fullName(booking.getClient()));
        ctx.setVariable("dayBefore", dayBefore);
        ctx.setVariable("serviceLine", ServiceLines.of(booking));
        ctx.setVariable("masterName", masterDisplayName(booking));
        ctx.setVariable("salonName", booking.getSalon() == null ? null : booking.getSalon().getName());
        ctx.setVariable("startsAt", formatStartsAt(booking));
        ctx.setVariable("address", address);
        ctx.setVariable("locationNote", address == null ? null : GuestVisitAddress.locationNote(booking));
        send(to, bookingReminderSubject(dayBefore, booking.getStartsAt()), "email/booking-reminder", ctx);
    }

    /** «Beautica: нагадування — ваш запис завтра|сьогодні о HH:mm» (Kyiv time). */
    static String bookingReminderSubject(boolean dayBefore, OffsetDateTime startsAt) {
        return "Beautica: нагадування — ваш запис " + (dayBefore ? "завтра" : "сьогодні") + " о "
                + startsAt.atZoneSameInstant(KYIV).format(TIME_FMT);
    }

    /**
     * Sends the client a "please leave a review" email after a booking is completed (Phase 18.5).
     *
     * <p>The {@code reviewUrl} deep link is scheme-guarded via {@link SchemeGuard#isAllowedScheme}
     * <em>before</em> the template is rendered so an unsafe scheme
     * can never reach the CTA. All template variables are system-derived — no free-text user input.
     *
     * @param to        the client's email address (CR/LF stripped by the shared {@code send} helper)
     * @param booking   the completed booking (client, master, service, startsAt read server-side)
     * @param reviewUrl the fully-built {@code https://.../bookings/{id}/review} deep link
     */
    public void sendReviewRequestEmail(String to, Booking booking, String reviewUrl) {
        if (lacksRecipient(to, "sendReviewRequestEmail")) {
            return;
        }
        if (!SchemeGuard.isAllowedScheme(reviewUrl)) {
            throw new IllegalArgumentException(
                    "reviewUrl must use https:// scheme or http://localhost — caller must validate before reaching email transport");
        }
        var ctx = new Context();
        ctx.setVariable("clientName", fullName(booking.getClient()));
        ctx.setVariable("masterName", masterDisplayName(booking));
        ctx.setVariable("serviceLine", ServiceLines.of(booking));
        ctx.setVariable("startsAt", formatStartsAt(booking));
        ctx.setVariable("reviewUrl", reviewUrl);
        send(to, "Оцініть візит", "email/review-request", ctx);
    }

    /**
     * Sends the PROVIDER a "this visit is still open — close it" nudge (Phase 29.5). {@code
     * bookingUrl} is scheme-guarded before rendering (mirrors {@link #sendReviewRequestEmail}).
     * The template renders only service name, client display name, and visit date/time — per the
     * locked track-25 rule, {@code clientComment}/{@code clientCancellationNote}/{@code
     * providerComment} are never passed into this context and never appear in this email.
     *
     * @param to        the provider's (master's) email address
     * @param booking   the elapsed, still-{@code CONFIRMED} booking
     * @param bookingUrl the fully-built {@code https://.../bookings/{id}} deep link
     */
    public void sendClosureReminderEmail(String to, Booking booking, String bookingUrl) {
        if (lacksRecipient(to, "sendClosureReminderEmail")) {
            return;
        }
        if (!SchemeGuard.isAllowedScheme(bookingUrl)) {
            throw new IllegalArgumentException(
                    "bookingUrl must use https:// scheme or http://localhost — caller must validate before reaching email transport");
        }
        var ctx = new Context();
        ctx.setVariable("clientName", resolveClientName(booking));
        ctx.setVariable("serviceLine", ServiceLines.of(booking));
        ctx.setVariable("startsAt", formatStartsAt(booking));
        ctx.setVariable("bookingUrl", bookingUrl);
        send(to, "Візит завершився — позначте його статус", "email/closure-reminder", ctx);
    }

    /**
     * Sends the CLIENT (or, via {@code NotificationService}, notifies a guest by SMS instead) the
     * "the salon closed and your booking is cancelled" e-mail (Phase 269/293 — {@code
     * SALON_CLOSED}). Visit-aware for the same reason {@link #sendNewBookingEmail} is: exactly ONE
     * outbox row is enqueued per VISIT (D12), keyed to the visit's representative booking, and the
     * template must name every declined service of that visit, not just the representative's.
     *
     * <p>Renders only the service name(s) and visit date/time via {@link #applyVisitVariables} —
     * no booking note of any kind ({@code clientComment}/{@code clientCancellationNote}/
     * {@code providerComment}) is read here or passed into the template context (locked track-25
     * rule, D10). {@link BookingVisit} exposes no accessor for any of them, so there is nothing to
     * accidentally wire in.
     */
    public void sendSalonClosedEmail(String to, BookingVisit visit) {
        if (lacksRecipient(to, "sendSalonClosedEmail")) {
            return;
        }
        var ctx = new Context();
        ctx.setVariable("clientName", fullName(visit.lead().getClient()));
        applyVisitVariables(ctx, visit);
        send(to, "Салон закрито — ваше бронювання скасовано", "email/salon-closed", ctx,
                icsFor(visit.items(), IcsMethod.CANCEL));
    }

    /**
     * Sends the CLIENT (or, via {@code NotificationService}, notifies a guest by SMS instead) the
     * "the master left the salon and your booking is cancelled" e-mail (Phase 298 — {@code
     * MASTER_REMOVED}). Visit-aware for the same reason {@link #sendSalonClosedEmail} is: exactly
     * ONE outbox row is enqueued per VISIT (D12), keyed to the visit's representative booking, and
     * the template must name every declined service of that visit, not just the representative's.
     *
     * <p>Deliberately NOT a reuse of {@link #sendSalonClosedEmail} — the salon did not close, only
     * the master left it, and the two facts must never be conflated in client-facing copy. A booking
     * with no salon is an independent master's: the copy then names no salon at all.
     *
     * <p>Renders only the service name(s) and visit date/time via {@link #applyVisitVariables} —
     * no booking note of any kind ({@code clientComment}/{@code clientCancellationNote}/
     * {@code providerComment}) is read here or passed into the template context (locked track-25
     * rule, D10). {@link BookingVisit} exposes no accessor for any of them, so there is nothing to
     * accidentally wire in.
     */
    public void sendMasterRemovedEmail(String to, BookingVisit visit) {
        if (lacksRecipient(to, "sendMasterRemovedEmail")) {
            return;
        }
        var ctx = new Context();
        ctx.setVariable("clientName", fullName(visit.lead().getClient()));
        applyVisitVariables(ctx, visit);
        boolean independent = visit.lead().getSalon() == null;
        ctx.setVariable("independent", independent);
        String subject = independent
                ? "Майстер більше не приймає — ваше бронювання скасовано"
                : "Майстра більше немає в салоні — ваше бронювання скасовано";
        send(to, subject, "email/master-removed", ctx, icsFor(visit.items(), IcsMethod.CANCEL));
    }

    /**
     * Sends the CLIENT the "one service line was cancelled" e-mail — the PER-ITEM decline
     * ({@code AppointmentTransitionService#declineAppointmentItem}, and every legacy single-service
     * decline). Exactly one service is named, because exactly one was cancelled; the rest of the
     * visit is still on. See {@link #sendVisitDeclinedEmail(String, BookingVisit)} for the
     * whole-visit twin, and {@code NotificationService#isWholeVisitDecline} for how the two routes
     * are told apart.
     */
    public void sendBookingDeclinedEmail(String to, Booking booking) {
        if (lacksRecipient(to, "sendBookingDeclinedEmail")) {
            return;
        }
        sendDeclined(to, BookingVisit.single(booking), booking.getProviderComment());
    }

    /**
     * Sends the CLIENT the "the whole visit was cancelled" e-mail — the provider declined the
     * appointment header and every service line with it
     * ({@code AppointmentTransitionService#declineAppointment}).
     *
     * <p>Naming every service is the point: one {@code STATUS_CHANGED} row is enqueued for the whole
     * visit, keyed to the lead booking, so this e-mail previously named ONE service out of N and the
     * client turned up for the others.
     *
     * <p>The note is read off {@link BookingVisit#lead()}, exactly as the per-item path reads it off
     * its booking. <b>On this route it is in practice always {@code null}</b>:
     * {@code AppointmentTransitionService#declineAppointment} writes the provider's reason onto the
     * APPOINTMENT header, not onto any item row, so {@code lead().getProviderComment()} has nothing
     * to render and the e-mail goes out reason-less. That is a known product gap awaiting a decision
     * — do not "fix" it by reaching into the header here; the whole-visit reason has to be threaded
     * through {@link BookingVisit} deliberately, or the header write has to fan out to the items.
     */
    public void sendVisitDeclinedEmail(String to, BookingVisit visit) {
        if (lacksRecipient(to, "sendVisitDeclinedEmail")) {
            return;
        }
        sendDeclined(to, visit, visit.lead().getProviderComment());
    }

    /** The one renderer both decline routes share, so their markup can never drift. */
    private void sendDeclined(String to, BookingVisit visit, String comment) {
        var ctx = new Context();
        ctx.setVariable("clientName", fullName(visit.lead().getClient()));
        applyVisitVariables(ctx, visit);
        ctx.setVariable("comment", comment);
        // Phase 496 (NTF-50): a CANCEL per declined booking removes the event its confirmation created.
        send(to, "Бронювання скасовано", "email/booking-declined", ctx, icsFor(visit.items(), IcsMethod.CANCEL));
    }

    /**
     * Sends a password-reset 6-digit OTP email (Phase A4 — replaces
     * {@code sendPasswordResetEmail}'s emailed reset-link with an OTP, mirroring
     * {@link #sendVerificationEmail} exactly).
     *
     * <p>Delivery failures are non-fatal and are swallowed after logging (template + exception
     * class only — {@code user}'s email is PII and is never logged). The caller dispatches
     * this method via {@code emailExecutor} in an {@code afterCommit} synchronization so the
     * email is never sent if the DB transaction rolls back.
     *
     * @param user   the account requesting the reset — {@code user.getEmail()} is the
     *               recipient; never logged. {@code reset-password-otp.html} does not
     *               reference the user's name, so it is deliberately NOT passed into the
     *               template context here (avoids exposing PII to a future template edit
     *               that adds a {@code ${firstName}} reference without re-auditing this
     *               method)
     * @param rawOtp the 6-digit code — passed ONLY as a template variable, never logged
     */
    public void sendPasswordResetOtpEmail(User user, String rawOtp) {
        try {
            var helper = buildMimeHelper(user.getEmail(), true);
            helper.setSubject("Код для скидання паролю Beautica");

            var ctx = new Context();
            ctx.setVariable("code", rawOtp);
            ctx.setVariable(LOGO_SRC_VARIABLE, logoSrc());
            String html = templateEngine.process("email/reset-password-otp", ctx);
            helper.setText(html, true);

            addLogo(helper);

            mailSender.send(helper.getMimeMessage());
        } catch (MailException e) {
            // Non-fatal: the user can request a new code. Phase 441: one ERROR at the transport (MailSendFailures).
            MailSendFailures.log(log, "email/reset-password-otp", e);
        } catch (MessagingException e) {
            // Non-fatal: delivery failure is acceptable; the user can request a new code.
            // The email is PII — never log it. Log template + exception type only.
            log.error("sendPasswordResetOtpEmail failed: template=email/reset-password-otp exception={}",
                    e.getClass().getSimpleName());
        }
    }

    /**
     * B516 (AUTH-D19) — the security-notice email after a phone change (to the confirmed email) or an email change
     * (to the PREVIOUS confirmed email). Carries only the masked new value and the fixed support line — never a code.
     * Fire-and-forget from {@code emailExecutor}: a delivery failure is logged by {@link #send} (template + class
     * only) and dropped, the change itself is already committed.
     */
    public void sendContactChangedEmail(String to, ContactChangeKind kind, String maskedNewValue) {
        sendContactChangedEmail(to, kind, maskedNewValue, null);
    }

    /**
     * B672 (D14, AUTH-117) — as above; for {@link ContactChangeKind#IDENTITY_LINKED} / {@code IDENTITY_UNLINKED} the
     * value is «<Provider> <masked provider email>» and {@code atLabel} is the time of the change (Kyiv time).
     */
    public void sendContactChangedEmail(String to, ContactChangeKind kind, String maskedNewValue, String atLabel) {
        if (lacksRecipient(to, "sendContactChangedEmail")) {
            return;
        }
        sendContactNoticeQuietly(to, kind, contactChangedContext(kind, maskedNewValue, atLabel),
                "sendContactChangedEmail");
    }

    /**
     * Phase 772 (D11) — the Telegram-connected notice, sent from the outbox: unlike {@link #sendContactChangedEmail}
     * a delivery failure propagates as {@link EmailDeliveryException}. D28: while the app settings are live the text
     * names them instead of {@code /stop} and the phone number.
     */
    public void sendTelegramLinkedEmail(String to, boolean appSettingsLive) {
        if (lacksRecipient(to, "sendTelegramLinkedEmail")) {
            return;
        }
        Context context = contactChangedContext(ContactChangeKind.TELEGRAM_LINKED, null, null);
        context.setVariable("appSettingsLive", appSettingsLive);
        send(to, contactChangedSubject(ContactChangeKind.TELEGRAM_LINKED), "email/contact-changed", context);
    }

    /**
     * Phase 772 (D29) — the {@link ContactChangeKind#PASSWORD} notice of an account that still has Telegram connected:
     * one more line, saying where to switch it off. Fire-and-forget like {@link #sendContactChangedEmail}.
     */
    public void sendPasswordChangedWithTelegramEmail(String to, String maskedProviders) {
        if (lacksRecipient(to, "sendPasswordChangedWithTelegramEmail")) {
            return;
        }
        Context context = contactChangedContext(ContactChangeKind.PASSWORD, maskedProviders, null);
        context.setVariable("telegramStillLinked", true);
        sendContactNoticeQuietly(to, ContactChangeKind.PASSWORD, context, "sendPasswordChangedWithTelegramEmail");
    }

    /** Fire-and-forget: the failure is already logged by {@code send}. */
    private void sendContactNoticeQuietly(String to, ContactChangeKind kind, Context context, String operation) {
        try {
            send(to, contactChangedSubject(kind), "email/contact-changed", context);
        } catch (EmailDeliveryException alreadyLogged) {
            log.debug("{} dropped after a logged delivery failure", operation);
        }
    }

    private static Context contactChangedContext(ContactChangeKind kind, String maskedNewValue, String atLabel) {
        var ctx = new Context();
        ctx.setVariable("phone", kind == ContactChangeKind.PHONE);
        ctx.setVariable("password", kind == ContactChangeKind.PASSWORD);
        ctx.setVariable("identityLinked", kind == ContactChangeKind.IDENTITY_LINKED);
        ctx.setVariable("identityUnlinked", kind == ContactChangeKind.IDENTITY_UNLINKED);
        ctx.setVariable("lockout", kind == ContactChangeKind.STEP_UP_LOCKOUT);
        ctx.setVariable("atLabel", atLabel);
        ctx.setVariable("maskedValue", maskedNewValue);
        ctx.setVariable("telegramLinked", kind == ContactChangeKind.TELEGRAM_LINKED);
        return ctx;
    }

    static String contactChangedSubject(ContactChangeKind kind) {
        return switch (kind) {
            case PHONE -> "Beautica: номер телефону змінено";
            case EMAIL -> "Beautica: email для сповіщень змінено";
            case PASSWORD -> "Beautica: пароль змінено";
            case IDENTITY_LINKED -> "Beautica: додано спосіб входу";
            case IDENTITY_UNLINKED -> "Beautica: спосіб входу відключено";
            case STEP_UP_LOCKOUT -> "Beautica: забагато невдалих спроб пароля";
            case TELEGRAM_LINKED -> "Beautica: Telegram підключено";
        };
    }

    /** The registration / email-verification code. */
    public void sendVerificationEmail(String to, String rawOtp) {
        sendEmailCode(to, rawOtp, false, "sendVerificationEmail");
    }

    /** The code confirming a notifications email («Email для сповіщень»): same template, its own body and footer. */
    public void sendNotificationEmailCode(String to, String rawOtp) {
        sendEmailCode(to, rawOtp, true, "sendNotificationEmailCode");
    }

    private void sendEmailCode(String to, String rawOtp, boolean notificationEmail, String what) {
        if (lacksRecipient(to, what)) {
            return;
        }
        try {
            var helper = buildMimeHelper(to, true);
            helper.setSubject("Код підтвердження Beautica");

            // Render template — code is ONLY passed as a context variable, never logged
            var ctx = new Context();
            ctx.setVariable("code", rawOtp);
            ctx.setVariable("notificationEmail", notificationEmail);
            ctx.setVariable(LOGO_SRC_VARIABLE, logoSrc());
            String html = templateEngine.process("email/verify-email", ctx);
            helper.setText(html, true);

            // Embed logo as CID inline attachment (or reference the hosted logo, Phase 374 D4)
            addLogo(helper);

            mailSender.send(helper.getMimeMessage());
        } catch (MailException e) {
            // Phase 441: one ERROR at the transport (MailSendFailures).
            MailSendFailures.log(log, "email/verify-email", e);
        } catch (MessagingException e) {
            log.error("{} failed: template=email/verify-email exception={}", what, e.getClass().getSimpleName());
            // delivery failure is non-fatal — caller retries via resend endpoint
        }
    }

    /**
     * Sends the provider a "client cancelled" notification (Phase 24.x / fixed track 25.x — D3).
     *
     * <p><b>Fix D3.</b> This previously set {@code comment} from {@code booking.getClientComment()}
     * — the booking-CREATION note (set once at POST /bookings, from
     * {@code CreateBookingRequest.clientComment}) — and rendered it under the template's
     * «Причина скасування» (cancellation reason) label. A client who wrote a creation-time note
     * ("please, no fragrance") and later cancelled with an unrelated reason would cause the
     * provider to see their creation note mislabeled as the cancellation reason, while the
     * client's ACTUAL cancellation note ({@code clientCancellationNote}, persisted by
     * {@code BookingService.cancelBooking} since the D2 fix) was silently dropped. Now
     * {@code cancellationNote} carries the real cancellation-time note under its own label. The booking-creation note
     * is not in this e-mail at all (phase 770 D6): the master reads it in the app, where it can be erased.
     */
    public void sendClientCancelledEmail(String to, Booking booking) {
        if (lacksRecipient(to, "sendClientCancelledEmail")) {
            return;
        }
        sendClientCancelledEmail(to, BookingVisit.single(booking));
    }

    /**
     * Phase 436 — the client-cancelled provider e-mail for one or more services: {@code serviceLines} gets one row
     * per cancelled service (visit order) under «Послуга»/«Послуги»; {@code startsAt} is the first one's start. The
     * cancellation note is the lead booking's, exactly as the single-booking e-mail had it.
     */
    public void sendClientCancelledEmail(String to, BookingVisit visit) {
        if (lacksRecipient(to, "sendClientCancelledEmail")) {
            return;
        }
        Booking booking = visit.lead();
        var ctx = new Context();
        ctx.setVariable("masterName", masterDisplayName(booking));
        ctx.setVariable("clientName", resolveClientName(booking));
        ctx.setVariable("serviceLabel", visit.isMultiService() ? "Послуги" : "Послуга");
        ctx.setVariable("serviceLines", ServiceLines.of(visit));
        ctx.setVariable("visitHeader", ServiceLines.visitHeader(visit));
        ctx.setVariable("startsAt", formatStartsAt(visit.startsAt()));
        ctx.setVariable("cancellationNote", booking.getClientCancellationNote());
        send(to, "Клієнт скасував бронювання", "email/booking-cancelled-provider", ctx);
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * B514 (NTF-56, NTF-D15) — a registered user of any role without a confirmed email (a phone-registered account
     * has {@code email = null} until one is added and confirmed, B516) gets no email at all; push and feed are
     * unaffected. Checked first in every recipient-addressed send, BEFORE any .ics is built (the ICS attendee is the
     * client's email), so the outbox row drains as a successful no-op instead of failing toward DEAD.
     */
    private static boolean lacksRecipient(String to, String what) {
        if (to == null || to.isBlank()) {
            log.debug("Skipping {} — recipient has no confirmed email", what);
            return true;
        }
        return false;
    }

    /**
     * Builds a {@link MimeMessageHelper} carrying the envelope every send path in this
     * service shares: the {@code UTF-8} charset, the platform {@code From} address, and the
     * CR/LF-stripped {@code To} (header-injection guard). Callers then set the subject + body
     * and add any inline CID attachments before handing {@link MimeMessageHelper#getMimeMessage()}
     * to {@link JavaMailSender#send}.
     *
     * <p>Extracted so future hardening of the common envelope propagates to <em>every</em> path
     * uniformly — the multipart verification/reset paths previously hand-rolled this setup and
     * could silently drift from {@link #send}.
     *
     * @param to        recipient address — CR/LF stripped to prevent header injection
     * @param multipart whether a multipart body is needed (required for inline CID images)
     */
    private MimeMessageHelper buildMimeHelper(String to, boolean multipart) throws MessagingException {
        MimeMessage message = mailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message, multipart, "UTF-8");
        helper.setFrom(fromAddress);
        helper.setTo(to.replaceAll("[\r\n]", ""));
        return helper;
    }

    private void send(String to, String subject, String template, Context ctx) {
        send(to, subject, template, ctx, List.of());
    }

    /**
     * Phase 496 — {@link #send(String, String, String, Context)} with one .ics attached; {@code null} is the old
     * behaviour exactly (no attachment part).
     */
    void send(String to, String subject, String template, Context ctx, @Nullable IcsAttachment ics) {
        send(to, subject, template, ctx, ics == null ? List.of() : List.of(ics));
    }

    private void send(String to, String subject, String template, Context ctx, List<IcsAttachment> icsAttachments) {
        try {
            ctx.setVariable(LOGO_SRC_VARIABLE, logoSrc());
            String html = templateEngine.process(template, ctx);
            MimeMessageHelper helper = buildMimeHelper(to, true);
            helper.setSubject(subject);
            helper.setText(html, true);
            addLogo(helper);
            addIcsAttachments(helper, icsAttachments);
            mailSender.send(helper.getMimeMessage());
        } catch (BrevoPermanentMailException ex) {
            // Phase 374 D5: the Brevo API rejected THIS message (bad parameter, unconvertible MIME). Not evidence
            // the provider is down, so it must not feed the e-mail breaker. Never thrown on the SMTP path.
            // Phase 441: BrevoApiMailSender already logged the ERROR; this is the WARN re-map.
            MailSendFailures.log(log, template, ex);
            throw new EmailDeliveryException(template, false);
        } catch (MailException ex) {
            // Phase 441: one ERROR per failed send at the transport (MailSendFailures); 'to' is never logged.
            MailSendFailures.log(log, template, ex);
            throw new EmailDeliveryException(template, true);
        } catch (MessagingException ex) {
            // 'to' is PII — never log it. Log template + exception type only.
            log.error("Failed to send email [template={}]: {}", template, ex.getClass().getSimpleName());
            // Propagate (no cause, no message echo): the outbox drain worker must take its
            // failedAttempt -> retry -> DEAD path instead of recording SENT for an undelivered mail.
            throw new EmailDeliveryException(template, true);
        } catch (Exception ex) {
            log.error("Unexpected error sending email [template={}]: {}", template, ex.getClass().getSimpleName());
            // Permanent/local (e.g. template render): fails the row, but is not evidence the relay is down.
            throw new EmailDeliveryException(template, false);
        }
    }

    /**
     * Phase 496 — each .ics as a {@code Content-Disposition: attachment} part of type
     * {@code text/calendar; charset=UTF-8; method=<METHOD>}. A plain attachment part is what the Brevo API path
     * ({@code MimeToBrevoPayloadMapper}) forwards as a base64 attachment, so both transports carry it.
     */
    private static void addIcsAttachments(MimeMessageHelper helper, List<IcsAttachment> icsAttachments)
            throws MessagingException {
        for (int i = 0; i < icsAttachments.size(); i++) {
            IcsAttachment ics = icsAttachments.get(i);
            helper.addAttachment(IcsAttachment.fileName(i + 1), new ByteArrayResource(ics.bytes()), ics.contentType());
        }
    }

    /** REQUEST .ics for the bookings still {@code CONFIRMED} — a booking cancelled before the drain gets none. */
    private List<IcsAttachment> requestIcs(List<Booking> bookings) {
        return icsFor(bookings.stream().filter(b -> b.getStatus() == BookingStatus.CONFIRMED).toList(),
                IcsMethod.REQUEST);
    }

    /**
     * One .ics per booking with a registered client (an account-less booking has no calendar to update). A row with
     * no id or no times (never a persisted booking) describes no event and gets none — the e-mail still goes out.
     * A booking whose event fails to build is skipped the same way: the calendar file is an extra and must never cost
     * the client the message itself (only the id and exception class are logged).
     */
    private List<IcsAttachment> icsFor(List<Booking> bookings, IcsMethod method) {
        List<IcsAttachment> result = new ArrayList<>(bookings.size());
        for (Booking booking : bookings) {
            if (booking.getClient() != null && booking.getId() != null && booking.getStartsAt() != null
                    && booking.getEndsAt() != null) {
                try {
                    result.add(IcsAttachment.of(BookingIcs.of(booking, organizerAddress(), clock.instant()), method));
                } catch (RuntimeException e) {
                    log.warn("Skipping .ics for booking {}: {}", booking.getId(), e.getClass().getSimpleName());
                }
            }
        }
        return result;
    }

    /** The bare address of {@code From} (a «Name &lt;addr&gt;» form is reduced to the addr). */
    private String organizerAddress() {
        try {
            return new InternetAddress(fromAddress).getAddress();
        } catch (AddressException e) {
            return fromAddress;
        }
    }

    /**
     * Joins a registered account's name parts, skipping any that are absent (2026-09 audit finding
     * 10 — the sibling of {@link #masterDisplayName(Booking)}'s defect).
     *
     * <p>{@code users.last_name} is NULLABLE ({@code V1__init_schema.sql}); {@code first_name} is
     * not, but is guarded on the same footing so this helper cannot render the literal string
     * {@code "null"} into a client- or provider-facing mail body from ANY input. Byte-identical
     * output to the previous concatenation for every both-parts-present name — the only case any
     * existing assertion pins.
     */
    private static String fullName(User user) {
        return joinNameParts(user.getFirstName(), user.getLastName());
    }

    /**
     * The single name-joining kernel for this class: {@code "First Last"}, {@code "First"},
     * {@code "Last"}, or {@code ""} — never {@code "First null"} and never a stray separator.
     *
     * <p>Extracted rather than inlined twice so {@link #fullName(User)} and
     * {@link #masterDisplayName(Booking)} cannot drift on spacing; {@link #resolveClientName(Booking)}
     * routes its guest branch through it for the same reason.
     */
    private static String joinNameParts(String firstName, String lastName) {
        boolean hasFirst = firstName != null && !firstName.isBlank();
        boolean hasLast = lastName != null && !lastName.isBlank();
        if (hasFirst && hasLast) {
            return firstName + " " + lastName;
        }
        if (hasFirst) {
            return firstName;
        }
        return hasLast ? lastName : "";
    }

    /**
     * The provider's name for the mail body — {@code Master#displayFirstName()} /
     * {@code displayLastName()}, never {@code getMaster().getUser()} (V157 / phase 294 D3).
     *
     * <p>An email is written about a HISTORICAL booking, and its master's staff account may have
     * been hard-deleted (salon deletion, 2026-09-04 reversal), leaving a detached {@code masters}
     * stub whose only content is the name snapshot taken at detach time. Reading the deleted
     * {@code users} row here would NPE; reading the snapshot renders exactly the name the client
     * saw when they booked.
     *
     * <p>Spacing is byte-identical to {@link #fullName(User)} for every both-parts-present name, so
     * no rendered mail body changes for any attached master (the existing assertions on
     * {@code "Майстер Іванов"} and friends are untouched).
     *
     * <p><b>Null-handling is NOT the raw concatenation it used to be</b> (2026-09 audit finding 9).
     * A DETACHED master legitimately carries a null {@code detached_last_name} —
     * {@code chk_masters_detachment_coherent} (V157) requires only the FIRST name, precisely because
     * {@code users.last_name} is itself nullable — so the old
     * {@code displayFirstName() + " " + displayLastName()} rendered the literal
     * {@code "Олена null"} into a CLIENT-FACING mail body. Both parts now route through
     * {@link #joinNameParts}, which emits present parts only.
     */
    private static String masterDisplayName(Booking booking) {
        Master master = booking.getMaster();
        return joinNameParts(master.displayFirstName(), master.displayLastName());
    }

    /**
     * Resolves the display name of the person who made this booking, for the master-facing
     * "new booking" / "client cancelled" emails. A guest (LINK) booking has no registered
     * account (V89 {@code chk_bookings_guest_fields} — {@code client_id} is null), so
     * {@code fullName(booking.getClient())} would NPE unconditionally for every guest
     * booking. Falls back to the OTP-verified guest identity, mirroring
     * {@code NotificationService.resolveClientName} and {@code BookingDetailResponse.from}.
     * This is the master's own booking, so surfacing the guest's name is not a PII leak;
     * {@code guestPhone} is intentionally never read here.
     */
    private static String resolveClientName(Booking booking) {
        User client = booking.getClient();
        if (client != null) {
            return fullName(client);
        }
        // Routed through the shared kernel (2026-09 audit finding 10) — same output as the previous
        // null-to-empty + trim() form for every input, including a guest with only one name part,
        // but now it cannot drift from fullName()/masterDisplayName() on spacing.
        return joinNameParts(booking.getGuestName(), booking.getGuestSurname());
    }

    private static String formatStartsAt(Booking booking) {
        return formatStartsAt(booking.getStartsAt());
    }

    private static String formatStartsAt(OffsetDateTime startsAt) {
        return startsAt.atZoneSameInstant(KYIV).format(DATE_FMT);
    }

    /**
     * Sets the three visit-shaped template variables the two visit-aware templates share, so
     * {@code new-booking.html} and {@code booking-confirmed.html} can never disagree about how a
     * multi-service visit is described:
     *
     * <ul>
     *   <li>{@code serviceLines} — every chained service line, in visit order; the template's
     *       {@code th:each} emits one table row per entry.</li>
     *   <li>{@code serviceLabel} — «Послуга» for one service, «Послуги» for several. Resolved in
     *       Java, not in Thymeleaf, so the wording is unit-testable and shared.</li>
     *   <li>{@code serviceLines} — one {@link ServiceLine} per service (time · name · duration · frozen
     *       price, NTF-52); the template's {@code th:each} renders them.</li>
     *   <li>{@code visitHeader} — «пт, 21 листопада, 14:00–16:30» (Kyiv).
     *       <b>{@code null} for a single-service booking</b>, which suppresses the row ({@code th:if}).</li>
     * </ul>
     *
     * <p>{@code startsAt} is taken from the visit ({@code items[0]}), not from {@code lead} — the
     * two are the same row for every create-time notification, but ordering by {@code startsAt}
     * survives a later per-item reschedule while "the row the outbox points at" does not.
     *
     * <p>No note field ({@code clientComment} / {@code clientCancellationNote} /
     * {@code providerComment}) is read here or passed into either context — locked track-25 rule.
     */
    private static void applyVisitVariables(Context ctx, BookingVisit visit) {
        ctx.setVariable("serviceLabel", visit.isMultiService() ? "Послуги" : "Послуга");
        ctx.setVariable("startsAt", formatStartsAt(visit.startsAt()));
        ctx.setVariable("serviceLines", ServiceLines.of(visit));
        ctx.setVariable("visitHeader", ServiceLines.visitHeader(visit));
    }
}
