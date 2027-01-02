package com.beautica.notification.inapp.service;

import com.beautica.service.entity.PlatformCategory;
import com.beautica.service.entity.ServiceTypeSuggestion;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.enums.BookingSource;
import com.beautica.booking.repository.BookingRepository.ReminderFeedTarget;
import com.beautica.notification.service.ReminderKind;
import com.beautica.master.entity.Master;
import com.beautica.moderation.service.ModerationOutcome;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.inapp.repository.InAppNotificationRepository;
import com.beautica.notification.telegram.account.TelegramAccountFanOut;
import com.beautica.salon.entity.Salon;
import com.beautica.salon.repository.SalonRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Write path for the in-app notification feed (phase 333) — event → recipient fan-out, one row per
 * recipient per visit/booking event, written in the SAME transaction as the triggering domain
 * change.
 *
 * <p><b>Deliberately separate from {@code NotificationOutboxService}</b> (design decision 1 of the
 * phase doc): not called from it, not derived from its drain worker, and never touches it. Push /
 * email / SMS stay completely dark while this feed lights up — {@code
 * verifyNoInteractions(notificationOutboxService)} assertions elsewhere in the codebase keep their
 * exact meaning; this class shares none of that seam.
 *
 * <p><b>{@code Propagation.MANDATORY} everywhere</b> (design decision 2): every method here REQUIRES
 * an already-open transaction — the same one that is about to commit the booking/review/invite
 * change — so a feed row exists if and only if that change committed. Insert is {@code ON CONFLICT DO
 * NOTHING} ({@link InAppNotificationRepository#insertForRecipients}), so a re-entrant call (a
 * retried transition, a per-booking loop inside one whole-visit operation) collapses to one row.
 *
 * <p><b>Audit-fix cycle 1, finding 1 (HIGH perf) — takes the caller's already-loaded entity, never
 * reloads.</b> Every event method below now accepts the {@code Booking} (or, for a visit event, one
 * already-loaded item {@code Booking} of the visit) the caller already holds — {@code BookingService},
 * {@code StaffBookingService}, {@code BookingCancellationService}, {@code
 * AppointmentTransitionService} and {@code ReviewService} all load this exact graph for their OWN
 * provider-authority checks or persistence before they ever reach this class, so a second {@code
 * bookingRepository.findByIdWithFullGraph}/{@code findByAppointmentIdWithGraph} reload here was pure
 * waste — caught scaling {@code AppointmentItemCompleteIT}'s and {@code StaffBookingIT}'s pinned JDBC
 * statement-count gates. This SUPERSEDES the phase-333 design ("loads its own graph, by id, at every
 * call site, never trusts a caller's already-managed entity") — that decoupling bought call sites
 * nothing in practice (every one of them already had the graph loaded) and cost a full reload every
 * time. Reading {@code booking.getClient()}/{@code .getMaster()}/{@code .getSalon()} and then
 * {@code .getId()} off those associations is FREE even when the caller's query did not {@code JOIN
 * FETCH} them: each is a {@code @ManyToOne} keyed by a FK column already present on the owning row,
 * so Hibernate constructs the association's proxy directly from that column with zero extra
 * statements, and reading only the proxy's identifier never triggers initialisation (the same trick
 * already relied on throughout this codebase for {@code Salon.owner.getId()} and {@code
 * Appointment.client.getId()} — see {@code BookingRepository#findByIdWithFullGraph}'s own javadoc).
 * Only touching a NON-id property of an unfetched association would cost a statement; nothing here
 * ever does that. This is also why {@code AppointmentRepository#findClientIdById} (finding 2) is
 * gone entirely — the same free proxy-id read serves every visit event that used to call it.
 *
 * <p><b>Finding 3 (MEDIUM perf) — one INSERT per event, not one per recipient.</b> {@link
 * InAppNotificationRepository#insertForRecipients} writes every recipient of ONE event in a single
 * {@code INSERT ... SELECT ... WHERE id IN (:recipientIds) ON CONFLICT DO NOTHING} statement, so an
 * event with K recipients (master + owner + N admins) costs ONE round trip, not K.
 *
 * <p><b>No notes, no names, no copy</b> (rule 8 of the phase doc) — every write below carries only
 * ids and the {@link InAppNotificationType}; {@code clientComment}/{@code providerComment}/
 * cancellation notes are never read by this class at all.
 */
@Service
@Slf4j
public class InAppNotificationService {

    /** Max ids per bulk-insert statement — far below the JDBC 32,767 bind-parameter limit. */
    static final int BULK_ID_CHUNK_SIZE = 1000;

    private final InAppNotificationRepository repository;
    private final SalonRepository salonRepository;
    private final InAppRecipientResolver recipientResolver;

    /**
     * Phase 339 (D4) — when {@code true}, every write uses the CTE twin that also enqueues one
     * {@code INAPP_PUSH} outbox row per inserted feed row, atomically. {@code false} (the default,
     * and prod's value until release) writes the plain insert and touches the outbox not at all.
     * Same property {@code FirebaseConfig} reads, so "push is live" has a single switch.
     */
    private final boolean pushEnabled;

    /** Phase 772 (D15) — the Telegram half of the fan-out. */
    private final TelegramAccountFanOut telegramFanOut;

    // Explicit constructor — @RequiredArgsConstructor cannot bind the @Value flag.
    public InAppNotificationService(
            InAppNotificationRepository repository,
            SalonRepository salonRepository,
            InAppRecipientResolver recipientResolver,
            @Value("${FIREBASE_ENABLED:false}") boolean pushEnabled,
            TelegramAccountFanOut telegramFanOut) {
        this.repository = repository;
        this.salonRepository = salonRepository;
        this.recipientResolver = recipientResolver;
        this.pushEnabled = pushEnabled;
        this.telegramFanOut = telegramFanOut;
    }

    /**
     * Rows 1/1w, 2, 3, 6, 7, 9, 10 of the matrix — every event keyed to ONE standalone booking (never
     * a visit).
     *
     * @param type        one of {@code BOOKING_CREATED}, {@code BOOKING_CANCELLED_BY_CLIENT},
     *                    {@code BOOKING_DECLINED}, {@code BOOKING_NOT_COMPLETED}, {@code
     *                    REVIEW_REQUESTED}, {@code BOOKING_CANCELLED_SALON_CLOSED}, {@code
     *                    BOOKING_CANCELLED_MASTER_REMOVED} — never {@code BOOKING_RESCHEDULED} (use
     *                    {@link #notifyRescheduled}), {@code REVIEW_RECEIVED} (use {@link
     *                    #notifyReviewReceived}) or {@code INVITE_ACCEPTED} (use {@link
     *                    #notifyInviteAccepted})
     * @param booking     the caller's own already-loaded, already-managed booking — becomes {@code
     *                    booking_id} on every row written, even when the booking also belongs to a
     *                    visit (a per-booking operation stays keyed to the booking, never the
     *                    appointment — see the class javadoc on {@code appointment_id} vs {@code
     *                    booking_id}). Never reloaded (finding 1) — {@code booking.getClient()}/
     *                    {@code .getMaster()}/{@code .getSalon()} are read directly.
     * @param actorUserId the user who performed the action — never itself a recipient (system jobs,
     *                    e.g. a guest link-cancel with no acting user, pass {@code null}, which is a
     *                    safe no-op against {@link Set#remove})
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyBookingEvent(InAppNotificationType type, Booking booking, UUID actorUserId) {
        UUID clientId = clientIdOf(booking);
        boolean walkIn = booking.getBookingSource() == BookingSource.STAFF;
        Set<UUID> recipients = recipientsForSimpleEvent(type, booking.getMaster(), booking.getSalon(), clientId, walkIn);
        recipients.remove(actorUserId);
        if (recipients.isEmpty()) {
            return;
        }
        UUID bookingId = booking.getId();
        UUID salonId = salonIdOf(booking.getSalon());
        String dedupKey = dedupKey(type, bookingId);
        write(type, recipients, bookingId, null, salonId, null, dedupKey);
        log.debug("in-app notify type={} bookingId={} recipients={}", type, bookingId, recipients.size());
    }

    /**
     * The visit-level twin of {@link #notifyBookingEvent} — called ONCE PER APPOINTMENT by
     * whole-visit operations ({@code AppointmentTransitionService}), never once per chained booking
     * (design decision 7 — visit granularity).
     *
     * @param type            one of the 7 types listed on {@link #notifyBookingEvent}
     * @param appointmentId   the visit; becomes {@code appointment_id} on every row written
     * @param representative  ANY one already-loaded item {@code Booking} of the visit (every item of
     *                        a visit shares one master/salon by construction — see {@code
     *                        AppointmentService#doCreateAppointment}'s single-master chain), typically
     *                        {@code items.get(0)} of the caller's own already-loaded item list. Its
     *                        {@code client}/{@code master}/{@code salon} associations are read the
     *                        same free, no-reload way {@link #notifyBookingEvent} reads them — see
     *                        this class's javadoc for why that is free even when the caller's query
     *                        did not {@code JOIN FETCH} {@code client}.
     * @param actorUserId     the user who performed the action — never itself a recipient
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyVisitEvent(
            InAppNotificationType type, UUID appointmentId, Booking representative, UUID actorUserId) {
        UUID clientId = clientIdOf(representative);
        boolean walkIn = representative.getBookingSource() == BookingSource.STAFF;
        Set<UUID> recipients = recipientsForSimpleEvent(
                type, representative.getMaster(), representative.getSalon(), clientId, walkIn);
        recipients.remove(actorUserId);
        if (recipients.isEmpty()) {
            return;
        }
        UUID salonId = salonIdOf(representative.getSalon());
        String dedupKey = dedupKey(type, appointmentId);
        write(type, recipients, null, appointmentId, salonId, null, dedupKey);
        log.debug("in-app notify type={} appointmentId={} recipients={}", type, appointmentId, recipients.size());
    }

    /**
     * Phase 436 — {@link #notifyVisitEvent(InAppNotificationType, UUID, Booking, UUID)} for an event that can happen
     * more than once on one visit (a guest's partial cancel by link): the de-dup key also carries
     * {@code occurrenceId} (the first booking the event touched, unique per occurrence), so a second occurrence is
     * not swallowed by the per-visit key's {@code ON CONFLICT DO NOTHING}. A retry of the SAME occurrence still
     * de-duplicates.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyVisitEvent(
            InAppNotificationType type, UUID appointmentId, Booking representative, UUID actorUserId,
            UUID occurrenceId) {
        Objects.requireNonNull(occurrenceId, "occurrenceId must not be null");
        UUID clientId = clientIdOf(representative);
        boolean walkIn = representative.getBookingSource() == BookingSource.STAFF;
        Set<UUID> recipients = recipientsForSimpleEvent(
                type, representative.getMaster(), representative.getSalon(), clientId, walkIn);
        recipients.remove(actorUserId);
        if (recipients.isEmpty()) {
            return;
        }
        UUID salonId = salonIdOf(representative.getSalon());
        String dedupKey = dedupKey(type, appointmentId) + ":" + occurrenceId;
        write(type, recipients, null, appointmentId, salonId, null, dedupKey);
        log.debug("in-app notify type={} appointmentId={} recipients={}", type, appointmentId, recipients.size());
    }

    /**
     * One event of {@link #notifyBookingEventsBulk}: {@code appointmentId == null} is a booking-keyed event
     * (the {@link #notifyBookingEvent} shape, keyed to {@code representative}), non-null a visit-keyed one (the
     * {@link #notifyVisitEvent(InAppNotificationType, UUID, Booking, UUID)} shape).
     */
    public record BookingEventTarget(Booking representative, UUID appointmentId) {

        public BookingEventTarget {
            Objects.requireNonNull(representative, "representative must not be null");
        }

        public static BookingEventTarget forBooking(Booking booking) {
            return new BookingEventTarget(booking, null);
        }

        public static BookingEventTarget forVisit(UUID appointmentId, Booking representative) {
            return new BookingEventTarget(representative, Objects.requireNonNull(appointmentId, "appointmentId"));
        }
    }

    /**
     * Phase 474 audit-fix (perf, finding 1) — MANY {@link #notifyBookingEvent}/{@link #notifyVisitEvent} calls of
     * one {@code type} in ONE statement ({@link InAppNotificationRepository#insertEventRowsBulk}), for a caller
     * that declines many visits in one write (the schedule-override mass decline). Every row — recipient set
     * (same {@link #recipientsForSimpleEvent} switch, actor removed), {@code booking_id}/{@code appointment_id},
     * {@code salon_id}, dedup key — equals what the per-event method would write for that target; only the
     * statement count changes. An empty {@code targets} (or every target recipient-less) writes nothing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyBookingEventsBulk(
            InAppNotificationType type, Collection<BookingEventTarget> targets, UUID actorUserId) {
        EventRows rows = new EventRows();
        for (BookingEventTarget target : targets) {
            addEventRows(rows, type, target, actorUserId);
        }
        if (rows.isEmpty()) {
            return;
        }
        int written = writeEventRows(type, rows);
        log.debug("in-app notify(bulk events) type={} events={} rowsWritten={}", type, targets.size(), written);
    }

    private void addEventRows(
            EventRows rows, InAppNotificationType type, BookingEventTarget target, UUID actorUserId) {
        Booking representative = target.representative();
        boolean walkIn = representative.getBookingSource() == BookingSource.STAFF;
        Set<UUID> recipients = recipientsForSimpleEvent(
                type, representative.getMaster(), representative.getSalon(), clientIdOf(representative), walkIn);
        recipients.remove(actorUserId);
        boolean visitKeyed = target.appointmentId() != null;
        UUID bookingId = visitKeyed ? null : representative.getId();
        String key = visitKeyed ? dedupKey(type, target.appointmentId()) : dedupKey(type, representative.getId());
        UUID salonId = salonIdOf(representative.getSalon());
        for (UUID recipient : recipients) {
            rows.add(recipient, bookingId, target.appointmentId(), salonId, key);
        }
    }

    private int writeEventRows(InAppNotificationType type, EventRows rows) {
        if (fansOut()) {
            return repository.insertEventRowsBulkWithFanOut(type.name(), rows.recipients(), rows.bookingIds(),
                    rows.appointmentIds(), rows.salonIds(), rows.dedupKeys(), pushEnabled,
                    telegramFanOut.enqueues(type));
        }
        return repository.insertEventRowsBulk(type.name(), rows.recipients(), rows.bookingIds(),
                rows.appointmentIds(), rows.salonIds(), rows.dedupKeys());
    }

    /** D15 — the plain insert only when push is off AND the Telegram role setting is empty. */
    private boolean fansOut() {
        return pushEnabled || telegramFanOut.configured();
    }

    /** Column-wise accumulator for {@link InAppNotificationRepository#insertEventRowsBulk}'s parallel arrays. */
    private static final class EventRows {
        private final List<UUID> recipients = new ArrayList<>();
        private final List<UUID> bookingIds = new ArrayList<>();
        private final List<UUID> appointmentIds = new ArrayList<>();
        private final List<UUID> salonIds = new ArrayList<>();
        private final List<String> dedupKeys = new ArrayList<>();

        void add(UUID recipient, UUID bookingId, UUID appointmentId, UUID salonId, String dedupKey) {
            recipients.add(recipient);
            bookingIds.add(bookingId);
            appointmentIds.add(appointmentId);
            salonIds.add(salonId);
            dedupKeys.add(dedupKey);
        }

        boolean isEmpty() {
            return recipients.isEmpty();
        }

        UUID[] recipients() {
            return recipients.toArray(UUID[]::new);
        }

        UUID[] bookingIds() {
            return bookingIds.toArray(UUID[]::new);
        }

        UUID[] appointmentIds() {
            return appointmentIds.toArray(UUID[]::new);
        }

        UUID[] salonIds() {
            return salonIds.toArray(UUID[]::new);
        }

        String[] dedupKeys() {
            return dedupKeys.toArray(String[]::new);
        }
    }

    /**
     * Row 3 (decline) and rows 6/7/9/10 (client-only) share one recipient shape switch; row 1/1w and
     * row 2 share {@link InAppRecipientResolver#providerSet}/{@link
     * InAppRecipientResolver#masterOnly}. Kept as ONE switch, called by both {@link
     * #notifyBookingEvent} and {@link #notifyVisitEvent}, so the matrix has a single implementation
     * regardless of which granularity triggered it.
     */
    private Set<UUID> recipientsForSimpleEvent(
            InAppNotificationType type, Master master, Salon salon, UUID clientId, boolean walkIn) {
        return switch (type) {
            // Row 1 / 1w — walk-ins notify ONLY the performing master (owner/admins excluded even
            // when they are the salon's staff, per the architect's "board already shows it" ruling);
            // client/APP/LINK creates notify the whole provider set.
            // B527 (NTF-67): a booking attached to a client account (guest link / walk-in matched by verified phone)
            // also reaches that client — the registered-client path (feed + push, "Вас записано"). The provider
            // set is unchanged. An APP create names the client as the actor, so the uniform actor-removal drops them.
            case BOOKING_CREATED -> withClient(walkIn
                    ? recipientResolver.masterOnly(master)
                    : recipientResolver.providerSet(master, salon), clientId);
            // Row 2 — client-initiated cancel; the client is always the actor, so it is excluded by
            // the uniform actor-removal step the two public callers perform, never by this switch.
            case BOOKING_CANCELLED_BY_CLIENT -> recipientResolver.providerSet(master, salon);
            // Row 3 — the client (never for a walk-in/guest, since clientId is null there by
            // construction) PLUS the performing master unconditionally ("your day changed" rule 6);
            // owner/admins who did not act get nothing.
            case BOOKING_DECLINED -> declineRecipients(master, clientId);
            // Rows 6, 7, 9, 10 — client only. A STAFF/guest booking's clientId is null, which makes
            // "walk-ins don't apply" and "guests get nothing" fall out for free rather than needing a
            // second guard here.
            case BOOKING_NOT_COMPLETED, REVIEW_REQUESTED,
                 BOOKING_CANCELLED_SALON_CLOSED, BOOKING_CANCELLED_MASTER_REMOVED -> clientOnly(clientId);
            default -> throw new IllegalArgumentException(
                    "notifyBookingEvent/notifyVisitEvent does not support " + type);
        };
    }

    private static Set<UUID> withClient(Set<UUID> providers, UUID clientId) {
        if (clientId != null) {
            providers.add(clientId);
        }
        return providers;
    }

    private Set<UUID> declineRecipients(Master master, UUID clientId) {
        Set<UUID> ids = recipientResolver.masterOnly(master);
        if (clientId != null) {
            ids.add(clientId);
        }
        return ids;
    }

    private static Set<UUID> clientOnly(UUID clientId) {
        Set<UUID> ids = new LinkedHashSet<>();
        if (clientId != null) {
            ids.add(clientId);
        }
        return ids;
    }

    /**
     * Row 4 — the one event whose recipient set depends on WHO initiated it, so it gets its own
     * entry point rather than a branch inside {@link #notifyBookingEvent}/{@link #notifyVisitEvent}.
     *
     * <p>The performing master ALWAYS gets an item (rule 6, "your day changed"), unless they are the
     * actor. For a non-walk-in booking, the OTHER side of the transaction also gets one: the client
     * when a provider moved it, or the owner + admins when the client moved it — an independent
     * master's own reschedule notification is already covered by the "always" master row, so no
     * second branch is needed for that case. Walk-ins ({@code source == STAFF}) restrict to the
     * performing-master cell only, per the matrix's walk-in rule — client/owner/admin never apply.
     *
     * @param booking             the already-loaded, already-managed booking that was rescheduled
     * @param initiatedByProvider mirrors the outbox's own {@code enqueueBookingRescheduled} flag
     * @param newStart            the new start instant — becomes the dedup-key suffix (epoch
     *                            seconds) so a SECOND reschedule to a DIFFERENT time is not silently
     *                            swallowed by the first reschedule's dedup row
     * @param actorUserId         the user who moved the booking — never itself a recipient
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyRescheduled(
            Booking booking, boolean initiatedByProvider, Instant newStart, UUID actorUserId) {
        writeReschedule(
                booking.getMaster(), booking.getSalon(), clientIdOf(booking),
                // B527: a walk-in attached to a client account (client != null) follows the registered path (NTF-67).
                booking.getBookingSource() == BookingSource.STAFF && booking.getClient() == null,
                booking.getId(), initiatedByProvider, newStart, actorUserId);
    }

    private void writeReschedule(
            Master master, Salon salon, UUID clientId, boolean walkIn,
            UUID bookingId, boolean initiatedByProvider, Instant newStart, UUID actorUserId) {
        Set<UUID> recipients = recipientResolver.masterOnly(master); // rule 6 — always, unless actor
        if (!walkIn) {
            if (initiatedByProvider) {
                if (clientId != null) {
                    recipients.add(clientId);
                }
            } else {
                recipients.addAll(recipientResolver.ownerAndAdmins(salon));
            }
        }
        recipients.remove(actorUserId);
        if (recipients.isEmpty()) {
            return;
        }
        UUID salonId = salonIdOf(salon);
        // Booking-keyed only: the visit-keyed whole-visit reschedule was removed in phase 475.
        String dedupKey = dedupKey(InAppNotificationType.BOOKING_RESCHEDULED, bookingId, newStart.getEpochSecond());
        write(InAppNotificationType.BOOKING_RESCHEDULED, recipients, bookingId, null, salonId, null, dedupKey);
        log.debug("in-app notify type=BOOKING_RESCHEDULED bookingId={} recipients={}",
                bookingId, recipients.size());
    }

    /**
     * Phase 495 (NTF-48) — the registered 24 h reminder's feed item: ONE row for the booking's client, booking-keyed
     * (never the visit — NTF-D11), pushed through the same {@code *WithFanOut} fan-out as every other row (NTF-12; the
     * B494 outbox e-mail row never pushes, NTF-S10). Providers never get it; a guest / walk-in / detached booking has
     * no client and writes nothing (NTF-08).
     *
     * <p>The dedup key carries the start (epoch seconds): a replayed sweep collapses on {@code ON CONFLICT DO
     * NOTHING}, while a reschedule (re-armed by B493) reminds again under a fresh key.
     *
     * <p>Takes a narrow projection, not a {@code Booking}, so the claimed rows never enter the persistence context
     * (no dirty-check of up to a batch of entities on the feed INSERT).
     *
     * <p>Phase 495 audit-fix cycle 2 (perf) — every claimed booking of one sweep tick in ONE statement
     * ({@link InAppNotificationRepository#insertEventRowsBulk} / its push twin), not one per booking: the sweep runs
     * this inside its claim transaction for up to a full batch. Each row (recipient, {@code booking_id},
     * {@code salon_id}, dedup key, {@code appointment_id}/{@code subject_user_id} {@code NULL}) is what the former
     * per-booking write produced; only the statement count changes. Targets without a client are skipped; if none is
     * left, nothing is written.
     *
     * @param targets the claimed bookings — {@code getClientId()} {@code null} for a guest / walk-in / detached booking
     *                (no row), {@code getSalonId()} {@code null} for an independent master
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyBookingRemindersBulk(Collection<? extends ReminderFeedTarget> targets) {
        notifyBookingRemindersBulk(targets, ReminderKind.H24);
    }

    /**
     * Phase 522 (NTF-48) — {@link #notifyBookingRemindersBulk(Collection)} for a given reminder window. The dedup key
     * carries the window so the 24 h and 2 h rows of one booking and start never collapse into each other:
     * {@link ReminderKind#H24} → {@code BOOKING_REMINDER:<id>:<epoch>} (the B495 key, byte-identical),
     * {@link ReminderKind#H2} → {@code BOOKING_REMINDER:<id>:<epoch>:H2} (admitted by V253's dedup-key CHECK).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyBookingRemindersBulk(Collection<? extends ReminderFeedTarget> targets, ReminderKind kind) {
        EventRows rows = new EventRows();
        for (ReminderFeedTarget target : targets) {
            if (target.getClientId() == null) {
                continue;
            }
            String key = reminderDedupKey(target.getId(), target.getStartsAt().toEpochSecond(), kind);
            rows.add(target.getClientId(), target.getId(), null, target.getSalonId(), key);
        }
        if (rows.isEmpty()) {
            return;
        }
        int written = writeEventRows(InAppNotificationType.BOOKING_REMINDER, rows);
        log.debug("in-app notify(bulk) type=BOOKING_REMINDER kind={} targets={} written={}", kind, targets.size(),
                written);
    }

    /**
     * Row 8 — a client→provider review just landed. Recipients are the rated master + the business
     * owner (never admins — the architect's noise-limiting decision). The client (the review's
     * author) is always the actor and is excluded by the same uniform removal every other method
     * uses, even though {@code ownerAndMasterOnly} would never have included them anyway.
     *
     * @param reviewId    the review's own id — carried for parity with the phase doc's signature and
     *                    for logging; NOT part of the dedup key (1 review per booking, by the locked
     *                    "review unit = the booking" rule, so the booking id alone is already unique)
     * @param booking     the already-loaded, already-managed reviewed booking
     * @param actorUserId the reviewing client — never itself a recipient
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyReviewReceived(UUID reviewId, Booking booking, UUID actorUserId) {
        Set<UUID> recipients = recipientResolver.ownerAndMasterOnly(booking.getMaster(), booking.getSalon());
        recipients.remove(actorUserId);
        if (recipients.isEmpty()) {
            return;
        }
        UUID bookingId = booking.getId();
        UUID salonId = salonIdOf(booking.getSalon());
        String dedupKey = dedupKey(InAppNotificationType.REVIEW_RECEIVED, bookingId);
        write(InAppNotificationType.REVIEW_RECEIVED, recipients, bookingId, null, salonId, null, dedupKey);
        log.debug("in-app notify type=REVIEW_RECEIVED reviewId={} bookingId={} recipients={}",
                reviewId, bookingId, recipients.size());
    }

    /**
     * Row 5 — a new teammate ({@code SALON_MASTER} or {@code SALON_ADMIN}) just accepted an invite.
     * Recipients are the owner + every OTHER active admin; the new teammate is the actor and is
     * excluded — including from their own freshly-created {@code SALON_ADMIN} row, which {@link
     * InAppRecipientResolver#ownerAndAdmins} would otherwise include (their {@code users} row is
     * already persisted with {@code role = SALON_ADMIN} by the time this is called).
     *
     * <p>Unlike every other method on this class, this one still resolves its {@code Salon} by id
     * (out of audit-fix cycle 1's scope — {@code InviteService#acceptInvite} only conditionally loads
     * a {@code Salon} several statements earlier, for a check whose scope does not overlap this
     * class's, so folding the two together is a separate, not-yet-audited change).
     *
     * @param salonId       the salon the invite was bound to
     * @param newMemberUserId the accepting user's own new id — {@code subject_user_id} on every row,
     *                      and the actor excluded from the recipient set
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyInviteAccepted(UUID salonId, UUID newMemberUserId) {
        salonRepository.findById(salonId).ifPresent(salon -> {
            Set<UUID> recipients = recipientResolver.ownerAndAdmins(salon);
            recipients.remove(newMemberUserId);
            if (recipients.isEmpty()) {
                return;
            }
            String dedupKey = InAppNotificationType.INVITE_ACCEPTED.name() + ":" + salonId + ":" + newMemberUserId;
            write(InAppNotificationType.INVITE_ACCEPTED, recipients, null, null, salonId, newMemberUserId, dedupKey);
            log.debug("in-app notify type=INVITE_ACCEPTED salonId={} newMemberUserId={} recipients={}",
                    salonId, newMemberUserId, recipients.size());
        });
    }

    /**
     * B516 (AUTH-D19) — the account's own security notice after a phone change or an email add / change, in the
     * caller's transaction (a rolled-back change writes nothing). One row for {@code userId} only, with
     * {@code subject_user_id = userId} and the changed value masked AT THE TIME OF THE CHANGE
     * ({@code masked_contact}; the read path shows it as stored, never the account's later value); dedup key
     * {@code TYPE:<userId>:<epoch seconds>}. Push rides the same CTE twin as every other row.
     *
     * @param maskedContact the new value already masked ({@code ContactMask}); {@code null} stores no value
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifySecurityNotice(InAppNotificationType type, UUID userId, String maskedContact,
                                     Instant changedAt) {
        if (!type.isSecurityNotice()) {
            throw new IllegalArgumentException("Not a security notice type: " + type);
        }
        String dedupKey = dedupKey(type, userId, changedAt.getEpochSecond());
        if (pushEnabled) {
            repository.insertSecurityNoticeWithPush(type.name(), userId, maskedContact, dedupKey);
        } else {
            repository.insertSecurityNotice(type.name(), userId, maskedContact, dedupKey);
        }
        log.debug("in-app notify type={}", type);
    }

    /**
     * Phase 372 — a platform admin approved or rejected a self-service category request. Notifies the
     * REQUESTER only (no salon fan-out; requests are platform-wide). Skips when the requester is gone
     * (legacy row / deleted user) — the decision still commits. Dedup key {@code TYPE:<categoryId>}
     * makes a replay a no-op even if the caller's own ALREADY_DECIDED guard were bypassed.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyCategoryRequestDecided(PlatformCategory category, boolean approved) {
        UUID requesterId = category.getRequestedByUserId();
        if (requesterId == null) {
            return;
        }
        InAppNotificationType type = approved
                ? InAppNotificationType.CATEGORY_REQUEST_APPROVED
                : InAppNotificationType.CATEGORY_REQUEST_REJECTED;
        writeRequestDecision(type, requesterId, category.getId(), null, dedupKey(type, category.getId()));
        log.debug("in-app notify type={} categoryRequestId={}", type, category.getId());
    }

    /** Phase 372 — suggestion counterpart of {@link #notifyCategoryRequestDecided}; key is {@code TYPE:<uuid>}. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifySuggestionDecided(ServiceTypeSuggestion suggestion, boolean approved) {
        UUID requesterId = suggestion.getRequestedByUserId();
        if (requesterId == null) {
            return;
        }
        InAppNotificationType type = approved
                ? InAppNotificationType.SERVICE_TYPE_SUGGESTION_APPROVED
                : InAppNotificationType.SERVICE_TYPE_SUGGESTION_REJECTED;
        writeRequestDecision(type, requesterId, null, suggestion.getId(), dedupKey(type, suggestion.getId()));
        log.debug("in-app notify type={} suggestionId={}", type, suggestion.getId());
    }

    /**
     * Phase 415 D6 / D8 — the feed rows for one {@code ModerationService#resolve} call, in its transaction (a rolled
     * back resolve writes nothing). Reporters get the outcome type; the author of removed content gets
     * {@code CONTENT_REMOVED} — ALSO when they reported it (audit-fix cycle 2: a salon team's reporting admin must not
     * be the only author without the row); the subject of a removed review gets
     * {@code REVIEW_ABOUT_YOU_REMOVED} — ALSO when they reported it (audit-fix SEC 3: dropping it for reporters would
     * let a salon team spot the reporter by comparing feeds) — unless they are the author (author wins). Author and
     * subject ids arrive pre-resolved as scalars, so nothing is loaded here while the caller's locks are held. All
     * groups go out in ONE statement (audit-fix PERF 5).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyModerationOutcome(ModerationOutcome outcome) {
        InAppNotificationType reporterType =
                ModerationOutcomeTypes.reporterType(outcome.targetType(), outcome.resolution());
        Set<UUID> reporters = outcome.reporterIds();

        Set<UUID> authors = new LinkedHashSet<>();
        if (ModerationOutcomeTypes.notifiesAuthor(outcome.targetType(), outcome.resolution())) {
            authors.addAll(outcome.authorIds());
        }
        Set<UUID> subjects = new LinkedHashSet<>();
        if (ModerationOutcomeTypes.notifiesSubject(outcome.targetType(), outcome.resolution())) {
            subjects.addAll(outcome.subjectIds());
            subjects.removeAll(outcome.authorIds());
        }

        List<UUID> recipientIds = new ArrayList<>();
        List<String> types = new ArrayList<>();
        addRows(recipientIds, types, reporters, reporterType);
        addRows(recipientIds, types, authors, InAppNotificationType.CONTENT_REMOVED);
        addRows(recipientIds, types, subjects, InAppNotificationType.REVIEW_ABOUT_YOU_REMOVED);
        if (!recipientIds.isEmpty()) {
            writeModerationOutcomes(recipientIds, types, outcome);
        }
        // D11: types and counts only — never a user id, comment or content.
        log.info("in-app moderation outcome targetType={} resolution={} reporterType={} reporters={} authors={} "
                        + "subjects={}", outcome.targetType(), outcome.resolution(), reporterType, reporters.size(),
                authors.size(), subjects.size());
    }

    private static void addRows(List<UUID> recipientIds, List<String> types, Set<UUID> group,
                                InAppNotificationType type) {
        for (UUID id : group) {
            recipientIds.add(id);
            types.add(type.name());
        }
    }

    private void writeModerationOutcomes(List<UUID> recipientIds, List<String> types, ModerationOutcome outcome) {
        UUID[] ids = recipientIds.toArray(UUID[]::new);
        String[] typeNames = types.toArray(String[]::new);
        String targetType = outcome.targetType().name();
        if (pushEnabled) {
            repository.insertModerationOutcomesWithPush(ids, typeNames, targetType, outcome.batchReportId());
            return;
        }
        repository.insertModerationOutcomes(ids, typeNames, targetType, outcome.batchReportId());
    }

    private void writeRequestDecision(
            InAppNotificationType type, UUID recipientId, Long categoryRequestId, UUID suggestionId,
            String dedupKey) {
        if (pushEnabled) {
            repository.insertRequestDecisionWithPush(
                    type.name(), recipientId, categoryRequestId, suggestionId, dedupKey);
            return;
        }
        repository.insertRequestDecision(type.name(), recipientId, categoryRequestId, suggestionId, dedupKey);
    }

    /**
     * Bulk counterpart of {@link #notifyBookingEvent} for the salon-closure / master-removal /
     * master-self-delete cascades — rows 9/10, client-only. ONE statement regardless of how many
     * visits {@code bookingIds} spans; see {@link InAppNotificationRepository#insertClientOnlyBulk}'s
     * javadoc for why a per-visit loop calling {@link #notifyBookingEvent} once per representative id
     * is a regression, not a simplification, on this call site.
     *
     * @param type        {@code BOOKING_CANCELLED_SALON_CLOSED} or {@code
     *                    BOOKING_CANCELLED_MASTER_REMOVED}
     * @param bookingIds  the cascade's per-visit representative booking ids — MUST be non-empty
     *                    (an empty {@code IN (...)} is a native-query syntax error, so callers guard
     *                    this the same way they already guard the outbox enqueue loop)
     * @param actorUserId the user who triggered the closure/removal — excluded defensively, though
     *                    structurally never a recipient of this row shape
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyClientOnlyBulk(InAppNotificationType type, Collection<UUID> bookingIds, UUID actorUserId) {
        if (bookingIds.isEmpty()) {
            return;
        }
        int written = 0;
        for (List<UUID> chunk : chunked(bookingIds)) {
            written += fansOut()
                    ? repository.insertClientOnlyBulkWithFanOut(type.name(), chunk, actorUserId, pushEnabled,
                            telegramFanOut.enqueues(type))
                    : repository.insertClientOnlyBulk(type.name(), chunk, actorUserId);
        }
        log.debug("in-app notify(bulk) type={} visits={} rowsWritten={}", type, bookingIds.size(), written);
    }

    /**
     * Bulk counterpart of {@link #notifyBookingEvent} for the CLIENT self-delete cascade — row 2,
     * provider set. ONE statement regardless of how many standalone-booking "visits" {@code
     * bookingIds} spans. See {@link InAppNotificationRepository#insertProviderSetBulk}'s javadoc.
     *
     * @param type        {@code BOOKING_CANCELLED_BY_CLIENT}
     * @param bookingIds  the cascade's per-visit representative booking ids — MUST be non-empty
     * @param actorUserId the deleting client's id — structurally never a recipient (the provider set
     *                    never includes the client), excluded defensively for uniformity
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyProviderSetBulk(InAppNotificationType type, Collection<UUID> bookingIds, UUID actorUserId) {
        if (bookingIds.isEmpty()) {
            return;
        }
        int written = 0;
        for (List<UUID> chunk : chunked(bookingIds)) {
            written += fansOut()
                    ? repository.insertProviderSetBulkWithFanOut(
                            type.name(), chunk, actorUserId, pushEnabled, telegramFanOut.enqueues(type))
                    : repository.insertProviderSetBulk(type.name(), chunk, actorUserId);
        }
        log.debug("in-app notify(bulk) type={} visits={} rowsWritten={}", type, bookingIds.size(), written);
    }

    /**
     * Splits {@code ids} into chunks of at most {@link #BULK_ID_CHUNK_SIZE} so a huge salon / master
     * cascade can never exceed the JDBC 32,767 bind-parameter ceiling of the {@code IN (:bookingIds)}
     * bulk inserts. At or below one chunk (the overwhelmingly common case) this yields exactly one
     * chunk — the statement count is unchanged.
     */
    static List<List<UUID>> chunked(Collection<UUID> ids) {
        List<UUID> all = ids instanceof List<UUID> list ? list : new ArrayList<>(ids);
        List<List<UUID>> chunks = new ArrayList<>((all.size() + BULK_ID_CHUNK_SIZE - 1) / BULK_ID_CHUNK_SIZE);
        for (int from = 0; from < all.size(); from += BULK_ID_CHUNK_SIZE) {
            chunks.add(all.subList(from, Math.min(from + BULK_ID_CHUNK_SIZE, all.size())));
        }
        return chunks;
    }

    /**
     * Audit-fix cycle 1, finding 3 — the single write point every per-event method above funnels
     * through: ONE {@link InAppNotificationRepository#insertForRecipients} statement for the WHOLE
     * {@code recipients} set, never a per-recipient loop. {@code recipients} is never empty here —
     * every caller already returned early on {@link Set#isEmpty()}.
     */
    private void write(
            InAppNotificationType type, Set<UUID> recipients, UUID bookingId, UUID appointmentId,
            UUID salonId, UUID subjectUserId, String dedupKey) {
        if (fansOut()) {
            repository.insertForRecipientsWithFanOut(type.name(), recipients, bookingId, appointmentId, salonId,
                    subjectUserId, dedupKey, pushEnabled, telegramFanOut.enqueues(type));
            return;
        }
        repository.insertForRecipients(
                type.name(), recipients, bookingId, appointmentId, salonId, subjectUserId, dedupKey);
    }

    /**
     * Free even when the caller's query never {@code JOIN FETCH}ed {@code client} — see this class's
     * javadoc for why reading only the FK-backed proxy's identifier costs no statement.
     */
    private static UUID clientIdOf(Booking booking) {
        return booking.getClient() != null ? booking.getClient().getId() : null;
    }

    private static UUID salonIdOf(Salon salon) {
        return salon != null ? salon.getId() : null;
    }

    private static String dedupKey(InAppNotificationType type, Long id) {
        return type.name() + ":" + id;
    }

    private static String dedupKey(InAppNotificationType type, UUID id) {
        return type.name() + ":" + id;
    }

    private static String dedupKey(InAppNotificationType type, UUID id, long suffix) {
        return type.name() + ":" + id + ":" + suffix;
    }

    /** B495 / B522 — the 24 h key is the plain 3-part form; every other window appends its {@link ReminderKind} name. */
    private static String reminderDedupKey(UUID bookingId, long startsAtEpochSecond, ReminderKind kind) {
        String key = dedupKey(InAppNotificationType.BOOKING_REMINDER, bookingId, startsAtEpochSecond);
        return kind == ReminderKind.H24 ? key : key + ":" + kind.name();
    }
}
