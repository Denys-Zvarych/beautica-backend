package com.beautica.notification.service;

import com.beautica.booking.entity.Booking;
import com.beautica.booking.enums.BookingSource;
import com.beautica.booking.enums.BookingStatus;
import com.beautica.booking.service.BookingSmsDispatcher;
import com.beautica.booking.service.GuestRescheduleSmsBudget;
import com.beautica.common.util.SchemeGuard;
import com.beautica.notification.entity.OutboxEventType;
import com.beautica.user.User;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/**
 * Thin notification-side facade that dispatches email and (guest-only) SMS notifications. Push is
 * NOT sent from here (phase 339): every Android push is fanned out from the in-app feed write path
 * via the {@code INAPP_PUSH} outbox event ({@code InAppPushDispatcher}), so each event has exactly
 * one push source.
 *
 * <p>Methods are synchronous — invoked by {@code NotificationOutboxDrainWorker}, which already
 * runs after the originating transaction has committed (Phase 3 of the drain: {@code
 * @Transactional(propagation = NOT_SUPPORTED)}), so SMS dispatch here needs no additional
 * afterCommit synchronization of its own (unlike {@code BookingCancellationService}, which fires
 * its guest SMS from inside the original request's transaction). The guest SMS is handed to
 * {@link BookingSmsDispatcher} (phase 390), so a provider stall never holds the drain batch. URL composition (and the HTTPS
 * scheme guard) for invite links lives in {@code InviteService.buildInviteLink}, not in this
 * class.
 */
@Slf4j
@Service
public class NotificationService {

    private final EmailNotificationService emailService;
    private final BookingSmsDispatcher bookingSmsDispatcher;
    private final GuestProviderCancellationSmsText guestCancellationSmsText;
    private final GuestRescheduleSmsText guestRescheduleSmsText;
    private final GuestRescheduleSmsBudget guestRescheduleSmsBudget;
    private final StaffInviteSmsChannel staffInviteSmsChannel;
    private final String frontendBaseUrl;

    /**
     * Phase 431 — the account-less sources whose guest phone may receive the reschedule SMS: an
     * OTP-verified LINK guest and a STAFF walk-in (user decision 2026-10-30). The walk-in's phone
     * already receives the phase 22.7 walk-in confirmation SMS; the reschedule copy is fixed text with
     * no provider-authored content, so the Phase 22.1 "provider-authored text to an unverified
     * number" concern does not apply. APP is listed out explicitly: an APP row with a null client is
     * a detached account, whose {@code guest_phone} is NULL by the CHECK anyway.
     */
    private static final Set<BookingSource> RESCHEDULE_SMS_SOURCES = EnumSet.of(BookingSource.LINK, BookingSource.STAFF);

    /**
     * Phase 408 (user decision 2026-10-28, reverses the phase 390 / 22.1 LINK-only scope) — the account-less
     * sources whose guest phone receives the provider-cancellation message (decline, salon closure, master
     * removal): an OTP-verified LINK guest and a STAFF walk-in with a phone. Fixed copy, no provider-authored
     * text (same reasoning as {@link #RESCHEDULE_SMS_SOURCES}). Delivered through {@code GuestMessageRouter}:
     * Telegram when that phone is linked, SMS otherwise.
     */
    private static final Set<BookingSource> PROVIDER_CANCELLATION_SMS_SOURCES =
            EnumSet.of(BookingSource.LINK, BookingSource.STAFF);

    // Explicit constructor — @RequiredArgsConstructor cannot bind the @Value frontend base URL.
    public NotificationService(
            EmailNotificationService emailService,
            BookingSmsDispatcher bookingSmsDispatcher,
            GuestProviderCancellationSmsText guestCancellationSmsText,
            GuestRescheduleSmsText guestRescheduleSmsText,
            GuestRescheduleSmsBudget guestRescheduleSmsBudget,
            StaffInviteSmsChannel staffInviteSmsChannel,
            @Value("${app.frontend.base-url}") String frontendBaseUrl
    ) {
        this.emailService = emailService;
        this.bookingSmsDispatcher = bookingSmsDispatcher;
        this.guestCancellationSmsText = guestCancellationSmsText;
        this.guestRescheduleSmsText = guestRescheduleSmsText;
        this.guestRescheduleSmsBudget = guestRescheduleSmsBudget;
        this.staffInviteSmsChannel = staffInviteSmsChannel;
        this.frontendBaseUrl = frontendBaseUrl;
    }

    // NOT @Async — called synchronously by NotificationOutboxDrainWorker

    /**
     * Notifies the PROVIDER of a new booking — or of a whole new multi-service visit.
     *
     * <p>Takes a {@link BookingVisit}, not a bare {@code Booking}, because exactly ONE
     * {@code NEW_BOOKING} outbox row is enqueued per visit (keyed to the first chained booking):
     * without the sibling rows this described only the lead service. A single-service booking
     * arrives as {@link BookingVisit#single(Booking)} and every value below collapses to the
     * scalar this method always read — the legacy copy is unchanged, character for character.
     */
    public void notifyNewBooking(BookingVisit visit) {
        Booking booking = visit.lead();
        User masterUser = providerRecipient(booking, "NEW_BOOKING");
        if (masterUser == null) {
            return;
        }
        emailService.sendNewBookingEmail(masterUser.getEmail(), visit);
    }

    /**
     * Whether this {@code DECLINED} outbox row describes the WHOLE visit or ONE service line of it.
     * There are two decline routes and only the appointment HEADER tells them apart:
     *
     * <ul>
     *   <li>{@code AppointmentTransitionService#declineAppointmentItem} — one service line is
     *       declined, its siblings stay {@code CONFIRMED}, the header stays {@code CONFIRMED}, and
     *       {@code STATUS_CHANGED} is enqueued against that ONE booking. Naming the whole visit here
     *       would tell the client that services they still have are cancelled.</li>
     *   <li>A whole-visit decline — the header AND every item end {@code DECLINED} (the batched
     *       schedule-override / closure cascades, or the last per-item decline collapsing the header).
     *       The dedicated whole-visit route ({@code declineAppointment}) was removed in phase 475.</li>
     * </ul>
     *
     * <p>The {@code isMultiService()} half is what makes a null header safe: a legacy booking with
     * no appointment, or a caller that could not resolve one, falls to the per-item wording — the
     * conservative default, identical to the pre-visit copy.
     *
     * <p>It does NOT, however, insulate the per-item route from the whole-visit branch in every
     * case, and an earlier version of this note wrongly claimed it did. Declining the LAST still-
     * CONFIRMED line collapses the header to {@code DECLINED}; by then every sibling is
     * {@code DECLINED} too, so the resolver's status filter retains them all and this predicate is
     * true on what was a PER-ITEM action. The copy that results is nevertheless correct — the visit
     * genuinely is fully cancelled at that point, and every service it names is one this client
     * booked and has now lost — so the branch is left as is deliberately.
     */
    private static boolean isWholeVisitDecline(BookingVisit visit) {
        return visit.appointmentStatus() == BookingStatus.DECLINED && visit.isMultiService();
    }

    /** @see #notifyNewBooking(BookingVisit) for why this takes a visit rather than a booking. */
    public void notifyBookingStatusChanged(BookingVisit visit) {
        notifyBookingStatusChanged(visit, null);
    }

    /**
     * Phase 408 audit-fix cycle 2 — as {@link #notifyBookingStatusChanged(BookingVisit)}, with the outbox entry id the
     * drain is processing, so a walk-in's cancellation budget reservation is reused (not re-spent) on a back-pressure
     * retry of the same row.
     */
    public void notifyBookingStatusChanged(BookingVisit visit, @Nullable UUID outboxEntryId) {
        Booking booking = visit.lead();
        // Guest (LINK) bookings have a null client (V89 chk_bookings_guest_fields) and no
        // account to notify by email/push. Repurposing PATCH /decline as provider-initiated
        // cancellation (Phase 24.2) makes "provider cancels a guest booking" a routine path —
        // without this guard, getClient().getEmail() below NPEs and the outbox entry dies
        // (mirrors the notifyReviewRequested guard).
        //
        // Phase 25.7: DECLINED is the one status a guest must still learn about — a declined
        // guest was previously told NOTHING. Sends an SMS instead of the email/push a registered
        // client gets. Phase 390: the SMS is the fixed GuestProviderCancellationSmsText copy — it
        // no longer carries the provider's note, service or master name (no provider free text). Every OTHER status (CONFIRMED/COMPLETED/
        // NOT_COMPLETED) stays the pre-25.7 clean no-op — do not widen this branch to a new
        // status without a dedicated guest-booking test (track 24.x fixed seven separate
        // client==null null-derefs in exactly this area).
        //
        // Phase 22.1 / 408 (security): the message half is gated on the SOURCE, not on the null client.
        // Phase 22.1 kept it LINK-only because a STAFF walk-in's phone is TYPED IN by a salon employee
        // and verified by nothing. Phase 408 (user decision 2026-10-28) widened it to STAFF walk-ins with a
        // phone (PROVIDER_CANCELLATION_SMS_SOURCES), and the 22.1 risk is contained instead of excluded:
        // the copy is fixed GuestProviderCancellationSmsText (no provider-authored text), and every STAFF
        // visit spends the shared per-phone budget once per window — its other cancelled services ride on
        // that charge (phase 478, GST-75: one message per cancelled service)
        // (GuestRescheduleSmsBudget#tryReserveWalkInCancellation, in sendLinkGuestProviderCancellationSms),
        // so typed-in numbers cannot be turned into an SMS relay. APP rows never reach this branch. Pinned by
        // NotificationServiceTest (#should_sendDeclineSms_when_staffWalkInBookingDeclined,
        // #should_skipWalkInCancellationSms_when_phoneBudgetExhausted,
        // #should_stillSendDeclineSms_when_linkGuestBookingDeclined).
        //
        // The null-client early return itself stays, and must: it is what keeps getClient()
        // .getEmail() below from NPEing. Narrowing this outer `if` to `client == null && LINK`
        // would drop a STAFF walk-in straight into the registered-client email/push path.
        //
        // Conjunct ORDER is deliberate — status first, source second. Both orders are equally
        // correct at runtime, but source-first short-circuits before reading the status on every
        // non-LINK row, which leaves the status stub unexercised in the CONFIRMED/COMPLETED/
        // NOT_COMPLETED no-op regression test and trips Mockito's UnnecessaryStubbingException.
        // Status-first also reads better: DECLINED is still the primary discriminator (25.7), and
        // the source gate narrows it.
        if (booking.getClient() == null) {
            if (booking.getStatus() == BookingStatus.DECLINED
                    && PROVIDER_CANCELLATION_SMS_SOURCES.contains(booking.getBookingSource())) {
                sendLinkGuestProviderCancellationSms(booking, "DECLINED",
                        guestCancellationSmsText.forDecline(booking, booking.getStartsAt()), outboxEntryId);
            } else {
                log.debug("Skipping STATUS_CHANGED notification for account-less guest booking {}", booking.getId());
            }
            return;
        }
        BookingStatus status = booking.getStatus();
        String clientEmail = booking.getClient().getEmail();
        String bookingId = booking.getId().toString();

        switch (status) {
            case CONFIRMED -> emailService.sendBookingConfirmedEmail(clientEmail, visit);
            // A decline arrives by TWO different routes and they need OPPOSITE copy — see
            // isWholeVisitDecline. Getting this wrong in either direction misinforms the client:
            // naming the whole visit for a per-item decline cancels services that are still on;
            // naming only the lead for a whole-visit decline (the pre-fix behaviour) leaves the
            // client believing the rest of the visit still stands, and they turn up for it.
            case DECLINED -> {
                if (isWholeVisitDecline(visit)) {
                    emailService.sendVisitDeclinedEmail(clientEmail, visit);
                } else {
                    emailService.sendBookingDeclinedEmail(clientEmail, booking);
                }
            }
            default -> log.debug("No notification action for booking status [{}], bookingId={}", status, bookingId);
        }
    }

    /**
     * Notifies the provider (master / salon-admin) that the client moved the booking to a new
     * time (Phase 19.2; copy updated Phase 24.4 — the booking stays {@code CONFIRMED} at the new
     * time, there is no re-approval step). Targets the master's user — the same recipient as
     * {@link #notifyNewBooking(BookingVisit)} — with «Бронювання перенесено» copy.
     */
    public void notifyBookingRescheduled(Booking booking) {
        User masterUser = providerRecipient(booking, "BOOKING_RESCHEDULED");
        if (masterUser == null) {
            return;
        }
        emailService.sendBookingRescheduledEmail(masterUser.getEmail(), booking);
    }

    /**
     * Phase 496 (NTF-49) — the registered client's own «ви перенесли запис» receipt (+ REQUEST .ics), dispatched from
     * its OWN {@code CLIENT_RESCHEDULE_RECEIPT} row (audit-fix cycle 1: the master's e-mail rides the separate
     * {@code BOOKING_RESCHEDULED} row, so neither retry repeats the other). E-mail only (NTF-D04); an account-less
     * booking or an inactive account gets nothing. Skipped once the booking left {@code CONFIRMED} (cancelled before
     * the drain), so a stale «you moved it» never follows a cancel receipt.
     */
    public void notifyClientRescheduleReceipt(Booking booking) {
        User client = activeClient(booking);
        if (client != null && booking.getStatus() == BookingStatus.CONFIRMED) {
            emailService.sendBookingRescheduledClientEmail(client.getEmail(), booking, true);
        }
    }

    /**
     * Notifies the CLIENT that the PROVIDER moved their booking to a new time (Phase 27.3 —
     * REVERSES the previously-locked "reschedule is client-only" decision; this is the
     * client-facing twin of {@link #notifyBookingRescheduled(Booking)}, which stays unchanged for
     * the client-initiated case).
     *
     * <p>A guest booking (LINK guest or STAFF walk-in) has no client account
     * ({@code booking.getClient() == null}) and so no email/push channel. Phase 431 (user decision
     * 2026-10-30): instead of the former silent skip, that guest gets ONE fixed-copy SMS naming the
     * NEW Kyiv date/time ({@link GuestRescheduleSmsText}) — see {@link #sendGuestRescheduleSms}. The
     * null-client branch still returns before {@code getClient().getEmail()}, so the registered-client
     * email path below is unchanged.
     *
     * <p>At most one SMS per outbox row: the whole-visit reschedule enqueues ONE row (the visit's first
     * item, whose start IS the new visit start) and a per-service move enqueues one row for the moved
     * service — the phase 390 decline cardinality, mirrored. Audit-fix cycle 1 bounds it further, see
     * {@link #sendGuestRescheduleSms}.
     *
     * <p>This 1-arg form is a row with no outbox context (a pre-431 row has no new start): the SMS is
     * sent only while the booking is {@code CONFIRMED}, with no retry de-duplication of the budget.
     */
    public void notifyBookingRescheduledClient(Booking booking) {
        notifyBookingRescheduledClient(booking, null, null);
    }

    /**
     * {@link #notifyBookingRescheduledClient(Booking)} with the outbox context of a phase 431 row.
     *
     * @param outboxEntryId    the dispatched row — de-duplicates the SMS budget reservation across a
     *                         back-pressure retry; {@code null} when there is none
     * @param newStartsEpochSec the payload's NEW start (epoch seconds); {@code null} on a pre-431 row
     */
    public void notifyBookingRescheduledClient(Booking booking, @Nullable UUID outboxEntryId,
                                               @Nullable Long newStartsEpochSec) {
        if (booking.getClient() == null) {
            if (RESCHEDULE_SMS_SOURCES.contains(booking.getBookingSource())) {
                sendGuestRescheduleSms(booking, outboxEntryId, newStartsEpochSec);
            } else {
                log.debug("Skipping client-facing BOOKING_RESCHEDULED for account-less guest booking {}", booking.getId());
            }
            return;
        }
        emailService.sendBookingRescheduledClientEmail(booking.getClient().getEmail(), booking);
    }

    /**
     * Phase 431 — on a PROVIDER-initiated reschedule, also e-mails the booking's PERFORMING MASTER
     * (salon master, or the salon owner performing their own booking) that the salon moved it, unless
     * that master is the actor (an independent master or owner moving their own booking gets nothing).
     * The master's in-app feed item and push already come from
     * {@code InAppNotificationService#notifyRescheduled} (rule 6, actor excluded); this adds only the
     * e-mail the master already gets for a client-initiated move.
     *
     * <p>Dispatched from its OWN outbox row ({@code MASTER_BOOKING_RESCHEDULED}, audit-fix cycle 1),
     * never chained with the client/guest notification: each has its own retry state, so a failing
     * master mail cannot block or DEAD the guest SMS, and a re-queued guest SMS never repeats this mail.
     * The row is enqueued only when the master is not the actor; the check here is defence in depth.
     *
     * @param actorUserId who moved the booking, from the outbox payload; {@code null} (a row written
     *                    before phase 431) is "unknown", and an unknown actor never gets the e-mail
     */
    public void notifyMasterOfProviderReschedule(Booking booking, @Nullable UUID actorUserId) {
        User masterUser = performingMasterUnlessActor(booking, actorUserId, "MASTER_BOOKING_RESCHEDULED");
        if (masterUser != null) {
            emailService.sendBookingRescheduledBySalonEmail(masterUser.getEmail(), booking);
        }
    }

    /**
     * Phase 431 — on a PROVIDER decline ({@code STATUS_CHANGED} row whose booking is {@code DECLINED}),
     * also e-mails the PERFORMING MASTER that the salon cancelled it, unless they are the actor. ONE
     * e-mail per row: a whole-visit decline names the whole visit (one row per visit), a per-service
     * decline names that service only — the same split {@link #isWholeVisitDecline} drives for the
     * client. The feed item and push already come from {@code InAppNotificationService}'s decline row
     * (performing master unless actor). No note and no guest phone reach the e-mail. Any other status
     * is a no-op. Dispatched from its OWN outbox row ({@code MASTER_BOOKING_DECLINED}), for the same
     * reason as {@link #notifyMasterOfProviderReschedule}.
     *
     * @param actorUserId who declined, from the outbox payload; {@code null} never gets the e-mail
     */
    public void notifyMasterOfProviderDecline(BookingVisit visit, @Nullable UUID actorUserId) {
        Booking booking = visit.lead();
        if (booking.getStatus() != BookingStatus.DECLINED) {
            return;
        }
        User masterUser = performingMasterUnlessActor(booking, actorUserId, "MASTER_BOOKING_DECLINED");
        if (masterUser != null) {
            emailService.sendBookingDeclinedBySalonEmail(masterUser.getEmail(),
                    isWholeVisitDecline(visit) ? visit : BookingVisit.single(booking));
        }
    }

    /**
     * The performing master's user, or {@code null} when the actor is unknown, the master is detached,
     * or the master IS the actor. Identifiers only in the log (Anti-Bug §I).
     */
    @Nullable
    private static User performingMasterUnlessActor(Booking booking, @Nullable UUID actorUserId, String type) {
        if (actorUserId == null) {
            return null;
        }
        User masterUser = providerRecipient(booking, type);
        if (masterUser == null || actorUserId.equals(masterUser.getId())) {
            return null;
        }
        return masterUser;
    }

    /**
     * Notifies the CLIENT (not the provider) that their completed visit can now be reviewed
     * (Phase 18.5). Builds a {@code /bookings/{id}/review} deep link from the configured frontend
     * base URL — scheme-guarded consistently with {@code InviteService.buildInviteLink} so an
     * unsafe {@code app.frontend.base-url} is rejected before the email is composed.
     */
    public void notifyReviewRequested(Booking booking) {
        // Guest (LINK) bookings have a null client (V89 chk_bookings_guest_fields) and no account
        // to leave a review with. A REVIEW_REQUESTED row should never be enqueued for one
        // (BookingService.completeBooking guards this), but the drain route must stay null-safe:
        // a clean no-op dispatch marks the entry SENT rather than NPEing it 3× into DEAD.
        if (booking.getClient() == null) {
            log.debug("Skipping REVIEW_REQUESTED for account-less guest booking {}", booking.getId());
            return;
        }
        String clientEmail = booking.getClient().getEmail();
        String reviewUrl = buildReviewUrl(booking.getId().toString());

        emailService.sendReviewRequestEmail(clientEmail, booking, reviewUrl);
    }

    /**
     * Notifies the PROVIDER (master / salon-admin) — never the client — that an elapsed {@code
     * CONFIRMED} booking is still awaiting closure (Phase 29.5/29.6). This is a work-queue nudge,
     * not a status change: dispatched purely from the {@code CLOSURE_REMINDER} outbox row a
     * separate, already-committed native claim wrote — this method (and everything it calls)
     * must never read or write {@code booking.status}, never call {@link
     * #notifyReviewRequested(Booking)}, and never call {@code
     * BookingService#computeProviderCanReviewClient} — see {@code ClosureReminderArchitectureTest}.
     *
     * <p>A guest (LINK) booking still has a real master to nudge (guests only lack a client
     * account — see {@link #notifyNewBooking(BookingVisit)}), so unlike the client-facing notify
     * methods above, there is no {@code booking.getClient() == null} guard to skip: the recipient
     * here never depends on the client existing.
     */
    public void notifyClosureReminder(Booking booking) {
        User masterUser = providerRecipient(booking, "CLOSURE_REMINDER");
        if (masterUser == null) {
            return;
        }
        String masterEmail = masterUser.getEmail();
        String bookingId = booking.getId().toString();

        emailService.sendClosureReminderEmail(masterEmail, booking, buildBookingUrl(bookingId));
    }

    /**
     * Notifies the CLIENT (or guest) that the salon they had a future booking with was deleted by
     * its owner, and the booking was auto-declined (Phase 269/293 — {@code SALON_CLOSED}).
     *
     * <p>Takes a {@link BookingVisit}, not a bare {@code Booking}, because exactly ONE
     * {@code SALON_CLOSED} outbox row is enqueued per VISIT (D12) — {@code visit} may therefore
     * describe several declined services at once; the email names all of them. A guest visit instead
     * gets one row per declined service (phase 478, GST-75), and each SMS names its own row's start —
     * for a pre-478 per-visit row that row is the earliest declined item, i.e. the visit start.
     *
     * <p><b>Per-audience delivery (D8).</b> A registered client (an account exists —
     * {@code booking.getClient() != null}) always has an email on file (schema-guaranteed,
     * {@code users.email NOT NULL}) — email + push. A guest ({@code LINK}) visit has no account
     * and no email; its {@code guestPhone} is OTP-verified, so it gets an SMS instead
     * (phase 390 — the fixed {@link GuestProviderCancellationSmsText#forSalonClosed} copy via
     * {@link #sendLinkGuestProviderCancellationSms}). Since phase 408 (user decision 2026-10-28) a
     * STAFF walk-in with a phone gets the same fixed-copy message ({@link #PROVIDER_CANCELLATION_SMS_SOURCES});
     * any other account-less row is a silent no-op.
     *
     * <p><b>No booking note is ever read here</b> (D10) — {@link BookingVisit} exposes no
     * accessor for {@code clientComment}/{@code clientCancellationNote}/{@code providerComment} by
     * construction, and this method does not read any of them off {@link BookingVisit#lead()}
     * either, unlike the decline path.
     */
    public void notifySalonClosed(BookingVisit visit) {
        notifySalonClosed(visit, null);
    }

    /** {@link #notifySalonClosed(BookingVisit)} with the drained outbox entry id (walk-in budget idempotency). */
    public void notifySalonClosed(BookingVisit visit, @Nullable UUID outboxEntryId) {
        Booking booking = visit.lead();
        if (booking.getClient() == null) {
            if (PROVIDER_CANCELLATION_SMS_SOURCES.contains(booking.getBookingSource())) {
                sendLinkGuestProviderCancellationSms(booking, "SALON_CLOSED",
                        guestCancellationSmsText.forSalonClosed(booking, booking.getStartsAt()), outboxEntryId);
            } else {
                log.debug("Skipping SALON_CLOSED notification for account-less non-LINK booking {}",
                        booking.getId());
            }
            return;
        }
        emailService.sendSalonClosedEmail(booking.getClient().getEmail(), visit);
    }

    /**
     * Notifies the CLIENT (or guest) that the master they had a future booking with was removed
     * from the salon, and the booking was auto-declined (Phase 298 — {@code MASTER_REMOVED}).
     * Deliberately NOT a reuse of {@link #notifySalonClosed(BookingVisit)} — the salon did not
     * close, only the master left it, and copy claiming the salon closed would be false in
     * billable SMS traffic.
     *
     * <p>Same per-visit / per-audience shape as {@link #notifySalonClosed(BookingVisit)}: takes a
     * {@link BookingVisit} (one {@code MASTER_REMOVED} row is enqueued per VISIT, D12), a
     * registered client gets email + push, a guest ({@code LINK}) visit gets the phase 390 SMS
     * ({@link GuestProviderCancellationSmsText#forMasterRemoved}; phase 435: no rebook link), and a STAFF walk-in with a phone gets the same message (phase 408,
     * {@link #PROVIDER_CANCELLATION_SMS_SOURCES}) — identical gate to the salon-closure path.
     *
     * <p>The email states the master is no longer working at this salon and the appointment was
     * cancelled — it must never imply the salon closed and must never name a replacement master
     * (no reassignment machinery exists). The guest SMS says only that the appointment was
     * cancelled, which is true for both cascades. No booking note is ever read here (same D10 posture as
     * {@link #notifySalonClosed(BookingVisit)} — {@link BookingVisit} exposes no note accessor).
     */
    public void notifyMasterRemoved(BookingVisit visit) {
        notifyMasterRemoved(visit, null);
    }

    /** {@link #notifyMasterRemoved(BookingVisit)} with the drained outbox entry id (walk-in budget idempotency). */
    public void notifyMasterRemoved(BookingVisit visit, @Nullable UUID outboxEntryId) {
        Booking booking = visit.lead();
        if (booking.getClient() == null) {
            if (PROVIDER_CANCELLATION_SMS_SOURCES.contains(booking.getBookingSource())) {
                sendLinkGuestProviderCancellationSms(booking, "MASTER_REMOVED",
                        guestCancellationSmsText.forMasterRemoved(booking, booking.getStartsAt()), outboxEntryId);
            } else {
                log.debug("Skipping MASTER_REMOVED notification for account-less non-LINK booking {}",
                        booking.getId());
            }
            return;
        }
        emailService.sendMasterRemovedEmail(booking.getClient().getEmail(), visit);
    }

    public void notifyClientCancelled(Booking booking) {
        User masterUser = providerRecipient(booking, "CLIENT_CANCELLED");
        if (masterUser == null) {
            return;
        }
        emailService.sendClientCancelledEmail(masterUser.getEmail(), booking);
    }

    /**
     * Phase 496 (NTF-49) — the registered client's own cancel receipt + CANCEL .ics, dispatched from its OWN
     * {@code CLIENT_CANCEL_RECEIPT} row (audit-fix cycle 1: the master's e-mail rides the separate
     * {@code CLIENT_CANCELLED} row, so neither retry repeats the other). Only the authenticated client self-cancel
     * enqueues that row (D4); an account-less booking or an inactive account gets nothing.
     */
    public void notifyClientCancelReceipt(Booking booking) {
        User client = activeClient(booking);
        if (client != null) {
            emailService.sendClientCancelReceiptEmail(client.getEmail(), booking);
        }
    }

    /** The booking's registered client when the account is active, else {@code null} (guest, detached, inactive). */
    @Nullable
    private static User activeClient(Booking booking) {
        User client = booking.getClient();
        return client != null && client.isActive() ? client : null;
    }

    /**
     * Phase 436 — the aggregated {@code CLIENT_CANCELLED} e-mail of one guest cancel-by-link request: ONE e-mail
     * listing every service in {@code visit} (exactly the services cancelled in that request).
     */
    public void notifyClientCancelled(BookingVisit visit) {
        User masterUser = providerRecipient(visit.lead(), "CLIENT_CANCELLED");
        if (masterUser == null) {
            return;
        }
        emailService.sendClientCancelledEmail(masterUser.getEmail(), visit);
    }

    /**
     * B520 (NTF-59) — sends the staff invite SMS ({@link StaffInviteSmsText}) to the invited phone, synchronously on the
     * outbox drain thread: invites are rare and the provider call is bounded by its client timeouts, and sending here
     * (not handed to a pool) lets a provider failure propagate so the drain retries the row (at-least-once, like the
     * invite e-mail it replaces). Not behind {@code app.booking.sms.enabled} (NTF-D14).
     *
     * <p>Audit-fix (perf) — the drain thread is protected by two bounds rather than a hand-off: the invite sender has
     * its own short timeouts ({@code app.sms.smsclub.invite-*-timeout}, 2 s + 3 s), and a transient provider failure
     * counts toward the outbox circuit breaker, so an SMSClub outage stalls a tick for at most the breaker threshold
     * × those timeouts before the remaining rows are deferred.
     *
     * <p>The caller built and scheme-checked the URL ({@code InviteService.buildInviteLink}).
     *
     * @param phoneE164 the invited {@code +380…} number
     * @param inviteUrl the join link — never logged
     * @param salonName the inviting salon's name
     */
    public void sendStaffInviteSms(String phoneE164, String inviteUrl, String salonName) {
        staffInviteSmsChannel.send(phoneE164, StaffInviteSmsText.render(salonName, inviteUrl));
    }

    /**
     * Phase 491 — e-mails the REQUESTER that their category request or service-type suggestion was
     * approved or rejected (NTF-35), from the live state pre-loaded by {@link RequestDecisionLoader}.
     * The address comes from the {@code users} row, never from the outbox payload.
     *
     * <p>D3 — a clean no-op (the row ends SENT, never DEAD) when the request row is gone, the account is
     * gone, the request's current requester is no longer the recipient (an account delete nulls it), or
     * the account is inactive. The reason reaches the e-mail only on a reject. Ids only in the log.
     *
     * @param target    the live request row, {@code null} when it no longer exists
     * @param recipient the recipient's account, {@code null} when it no longer exists
     */
    public void notifyRequestDecided(RequestDecisionEvent event, @Nullable RequestDecisionTarget target,
                                     @Nullable User recipient) {
        String skip = requestDecisionSkipReason(event, target, recipient);
        if (skip != null) {
            log.debug("Skipping REQUEST_DECIDED e-mail kind={} requestId={}: {}", event.kind(), event.requestId(), skip);
            return;
        }
        emailService.sendRequestDecisionEmail(recipient.getEmail(), event.kind(), event.approved(),
                target.name(), event.approved() ? null : target.reason());
    }

    @Nullable
    private static String requestDecisionSkipReason(RequestDecisionEvent event, @Nullable RequestDecisionTarget target,
                                                    @Nullable User recipient) {
        if (target == null) {
            return "request gone";
        }
        if (recipient == null) {
            return "recipient gone";
        }
        if (!event.recipientUserId().equals(target.requestedByUserId())) {
            return "requester changed";
        }
        return recipient.isActive() ? null : "recipient inactive";
    }

    /**
     * Phase 494 (NTF-47) — a registered client's 24 h / 2 h reminder e-mail for ONE APP booking (NTF-D11), from the
     * drain's live re-read of the booking. E-mail only (NTF-D04). A clean no-op (row SENT, nothing sent) when the
     * booking is no longer {@code CONFIRMED}, its start moved out of the window the sweep claimed it from (a reschedule
     * re-arms the flags, GST-77, so the next sweep reminds about the new time instead), or the client account is gone
     * or inactive. Ids only in the log.
     *
     * @param claimedAt the sweep tick that claimed it (payload {@code claimedAt}); {@code null} (unreadable) skips
     */
    public void notifyBookingReminder(Booking booking, ReminderKind kind, Instant claimedAt) {
        String skip = bookingReminderSkipReason(booking, kind, claimedAt);
        if (skip != null) {
            log.debug("Skipping BOOKING_REMINDER kind={} booking={}: {}", kind, booking.getId(), skip);
            return;
        }
        emailService.sendBookingReminderEmail(booking.getClient().getEmail(), booking, kind);
    }

    @Nullable
    private static String bookingReminderSkipReason(Booking booking, ReminderKind kind, Instant claimedAt) {
        if (booking.getStatus() != BookingStatus.CONFIRMED) {
            return "not confirmed";
        }
        if (claimedAt == null || !kind.isInWindow(booking.getStartsAt(), claimedAt)) {
            return "start moved out of the claimed window";
        }
        User client = booking.getClient();
        if (client == null) {
            return "client gone";
        }
        return client.isActive() ? null : "client inactive";
    }

    /**
     * Builds the booking-scoped review deep link and guards the frontend base URL scheme
     * (mirrors {@code InviteService.buildInviteLink}). The booking id is a UUID string, so no
     * URL-encoding is required for the path segment.
     */
    private String buildReviewUrl(String bookingId) {
        if (!SchemeGuard.isAllowedScheme(frontendBaseUrl)) {
            throw new IllegalStateException(
                    "app.frontend.base-url must use HTTPS scheme for non-localhost origins");
        }
        return frontendBaseUrl + "/bookings/" + bookingId + "/review";
    }

    /**
     * Builds the booking-detail deep link for the closure-reminder email's CTA (Phase 29.5) —
     * {@code {FRONTEND_BASE_URL}/bookings/{id}}, mirroring {@link #buildReviewUrl(String)}'s
     * scheme guard. Mobile phase 230 handles the app-side routing for this link.
     */
    private String buildBookingUrl(String bookingId) {
        if (!SchemeGuard.isAllowedScheme(frontendBaseUrl)) {
            throw new IllegalStateException(
                    "app.frontend.base-url must use HTTPS scheme for non-localhost origins");
        }
        return frontendBaseUrl + "/bookings/" + bookingId;
    }

    /**
     * Phase 390 — queues the provider-cancellation SMS for a {@code LINK} guest. One call per outbox
     * row, and since phase 478 (GST-75) every guest row is per declined SERVICE line (manual decline,
     * day-off / narrowed-hours override, salon closure, master removal or deletion, client block), so a
     * guest gets one message per cancelled service, naming that service's own time. The text comes
     * from {@link GuestProviderCancellationSmsText} and carries no provider-authored content.
     *
     * <p>Phase 408 widened the callers to STAFF walk-ins with a phone (user decision 2026-10-28, reversing
     * the Phase 22.1 / 390 LINK-only scope; see {@link #PROVIDER_CANCELLATION_SMS_SOURCES}). The name is kept
     * for history. Only those branches may call this — never an APP booking. The message goes through
     * {@code GuestMessageRouter} (Telegram when linked, else SMS) inside {@link BookingSmsDispatcher}.
     *
     * <p>{@link BookingSmsDispatcher} owns the send-failure swallow-and-log (kind + exception class only, never
     * the phone or the text — Anti-Bug §I) and the {@code app.booking.sms.enabled} gate (it holds
     * the gated {@code SmsService} bean). This runs on the outbox drain thread, which only ever sees
     * committed rows, so a rolled-back cancellation can never reach it.
     */
    private void sendLinkGuestProviderCancellationSms(Booking lead, String eventType, String text,
                                                      @Nullable UUID outboxEntryId) {
        String phone = lead.getGuestPhone();
        if (phone == null || phone.isBlank()) {
            log.warn("Guest {} (booking {}) has no guestPhone — skipping SMS", eventType, lead.getId());
            return;
        }
        // Phase 408 audit-fix (security MEDIUM): a walk-in's phone was typed by staff, so its cancellation message
        // spends the shared per-phone budget, charged once per visit per window (phase 478: the visit's other
        // cancelled services ride on that charge); silent skip when exhausted. LINK guests (OTP-verified) are
        // unchanged.
        if (lead.getBookingSource() == BookingSource.STAFF && !guestRescheduleSmsBudget.tryReserveWalkInCancellation(
                lead.getId(), lead.getAppointment() == null ? null : lead.getAppointment().getId(), phone,
                outboxEntryId)) {
            return;
        }
        // dispatchOrThrow, never dispatch: this runs on the outbox drain, which can retry. A
        // saturated smsSendExecutor must reach the drain's backpressure branch (row back to PENDING,
        // no attempt counted) instead of being swallowed and the row marked SENT with the SMS lost.
        // Safe to retry because the SMS is the ONLY side effect of every LINK-guest branch.
        bookingSmsDispatcher.dispatchOrThrow(BookingSmsDispatcher.Kind.GUEST_PROVIDER_CANCELLATION,
                lead.getMaster().getId(), phone, text);
    }

    /**
     * Whether dispatching an outbox row of {@code type} for {@code lead} would hand an SMS to
     * {@link BookingSmsDispatcher#dispatchOrThrow} — i.e. whether it reaches
     * {@link #sendLinkGuestProviderCancellationSms} through the {@code STATUS_CHANGED}/DECLINED,
     * {@code SALON_CLOSED} or {@code MASTER_REMOVED} LINK-guest branch, or (phase 431) the
     * {@code BOOKING_RESCHEDULED} guest branch ({@link #routesToGuestRescheduleSms}), with a phone to send to.
     *
     * <p>Read-only, no side effects. Lets {@code NotificationOutboxDrainWorker} defer the batch's
     * remaining SMS rows once the SMS pool has pushed back, without submitting each one to be refused.
     * Must mirror those three branches exactly; parity is pinned in {@code NotificationServiceTest}.
     */
    public boolean routesToLinkGuestSms(OutboxEventType type, Booking lead) {
        if (type == OutboxEventType.BOOKING_RESCHEDULED) {
            return routesToGuestRescheduleSms(lead);
        }
        if (lead.getClient() != null || !PROVIDER_CANCELLATION_SMS_SOURCES.contains(lead.getBookingSource())
                || lead.getGuestPhone() == null || lead.getGuestPhone().isBlank()) {
            return false;
        }
        return switch (type) {
            case STATUS_CHANGED -> lead.getStatus() == BookingStatus.DECLINED;
            case SALON_CLOSED, MASTER_REMOVED -> true;
            default -> false;
        };
    }

    /**
     * Phase 431 — the {@code BOOKING_RESCHEDULED} half of {@link #routesToLinkGuestSms}: mirrors the
     * guest branch of {@link #notifyBookingRescheduledClient} (null client, LINK or STAFF source, a
     * phone, still {@code CONFIRMED}). An UPPER bound, which is all the drain's back-pressure deferral
     * needs: it cannot see the payload (a superseded start, or a pre-27.3 row with no
     * {@code initiatedBy}, which a guest can never write since guests cannot reschedule) nor the send
     * budget (a DB read); such rows are merely deferred with the batch's SMS rows while the SMS pool
     * is saturated.
     */
    private boolean routesToGuestRescheduleSms(Booking lead) {
        return lead.getClient() == null && RESCHEDULE_SMS_SOURCES.contains(lead.getBookingSource())
                && lead.getStatus() == BookingStatus.CONFIRMED
                && lead.getGuestPhone() != null && !lead.getGuestPhone().isBlank();
    }

    /**
     * Phase 431 — queues the reschedule SMS for an account-less guest. Mirrors
     * {@link #sendLinkGuestProviderCancellationSms}: the no-phone skip (which also covers an anonymised
     * guest — phase 373 nulls {@code guest_phone}), {@code dispatchOrThrow} so a saturated SMS pool
     * re-queues the row rather than losing the message, and the {@code app.booking.sms.enabled} gate
     * held by {@link BookingSmsDispatcher}'s {@code SmsService}. Neither the phone nor the text is
     * logged.
     *
     * <p>Audit-fix cycle 1 (security HIGH) — a provider can move one booking at will, so the send is
     * bounded, cheapest check first:
     * <ol>
     *   <li><b>Stale / cancelled:</b> skipped unless the booking is still {@code CONFIRMED} — no SMS
     *       for a booking cancelled or declined before the drain.</li>
     *   <li><b>Burst collapse:</b> skipped unless the booking still starts at the row's NEW start, so
     *       N quick moves send ONE SMS, for the last move. A pre-431 row (no start) skips this check.</li>
     *   <li><b>Per-phone budget:</b> {@link GuestRescheduleSmsBudget#tryReserve} — 5 per phone per
     *       rolling hour, shared with the walk-in confirmation SMS; silent (SMS skipped only).</li>
     * </ol>
     * The per-booking bound (5 provider reschedules per guest booking/visit per 24 h) is enforced on
     * the reschedule REQUEST, not here.
     * Each skip affects the SMS only; logs carry the booking id, never the phone.
     */
    private void sendGuestRescheduleSms(Booking booking, @Nullable UUID outboxEntryId,
                                        @Nullable Long newStartsEpochSec) {
        String phone = booking.getGuestPhone();
        if (phone == null || phone.isBlank()) {
            log.warn("Guest BOOKING_RESCHEDULED (booking {}) has no guestPhone — skipping SMS", booking.getId());
            return;
        }
        if (booking.getStatus() != BookingStatus.CONFIRMED) {
            log.debug("Guest BOOKING_RESCHEDULED (booking {}) is no longer CONFIRMED — skipping SMS", booking.getId());
            return;
        }
        if (newStartsEpochSec != null && booking.getStartsAt().toEpochSecond() != newStartsEpochSec) {
            log.debug("Guest BOOKING_RESCHEDULED (booking {}) was superseded by a later move — skipping SMS",
                    booking.getId());
            return;
        }
        if (!guestRescheduleSmsBudget.tryReserve(booking.getId(), phone, outboxEntryId)) {
            return;
        }
        bookingSmsDispatcher.dispatchOrThrow(BookingSmsDispatcher.Kind.GUEST_PROVIDER_RESCHEDULE,
                booking.getMaster().getId(), phone,
                guestRescheduleSmsText.render(booking));
    }

    /**
     * The PROVIDER-side recipient of a booking notification, or {@code null} when there is nobody
     * left to notify.
     *
     * <p>V157 / phase 294 D1 made {@code masters.user_id} nullable: when a salon is deleted the
     * staff {@code users} row is hard-deleted and the historical {@code masters} row survives as a
     * name-only stub with no mailbox, no device token and no account. Every provider-facing
     * notification below therefore starts here and returns early on a detached master instead of
     * NPEing deep inside the mail/push transport.
     *
     * <p>Unreachable as of phase 294 — nothing detaches a master yet (D6). It exists so phase 295's
     * delete cannot turn a notification into a 500.
     *
     * <p>The log line carries identifiers only: no email, no name, no phone (Anti-Bug §I).
     */
    @Nullable
    private static User providerRecipient(Booking booking, String notificationType) {
        User masterUser = booking.getMaster().getUser();
        if (masterUser == null) {
            log.info("Skipping {} for booking {} — master {} is detached (staff account deleted)",
                    notificationType, booking.getId(), booking.getMaster().getId());
        }
        return masterUser;
    }
}
