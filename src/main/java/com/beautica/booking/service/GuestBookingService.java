package com.beautica.booking.service;

import com.beautica.common.security.ReviewAccountWall;
import com.beautica.booking.domain.ServiceBookability;
import com.beautica.booking.domain.GuestCancelToken;
import com.beautica.booking.dto.AvailableSlotResponse;
import com.beautica.booking.dto.BookingLinkKind;
import com.beautica.booking.dto.BookingPriceRange;
import com.beautica.booking.domain.GuestConsent;
import com.beautica.booking.domain.GuestConfirmationSmsText;
import com.beautica.booking.dto.GuestBookingRequest;
import com.beautica.booking.dto.GuestBookingResponse;
import com.beautica.notification.telegram.link.GuestTelegramLinkService;
import com.beautica.notification.telegram.link.dto.TelegramAvailability;
import com.beautica.booking.entity.Appointment;
import com.beautica.booking.crypto.GuestCancelTokenCipher;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.repository.AppointmentRepository;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.client.service.ClientPhoneAttachService;
import com.beautica.user.User;
import com.beautica.common.TimeZones;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.util.Placeholders;
import com.beautica.auth.phoneotp.GuestTokenProvider;
import com.beautica.config.BookingSmsProperties;
import com.beautica.master.dto.MasterWorkingDayResponse;
import com.beautica.master.entity.Master;
import com.beautica.master.repository.MasterRepository;
import com.beautica.moderation.service.BookingBlockGuard;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.inapp.service.InAppNotificationService;
import com.beautica.notification.service.NotificationOutboxService;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.service.repository.MasterServiceRepository;
import com.beautica.service.service.SalonCatalogCacheEvictor;
import io.jsonwebtoken.JwtException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Creates auto-confirmed guest (LINK) bookings from the public booking link
 * (Phase 13.3). A phone-verified guest holding a {@code type=GUEST} JWT picks a
 * free slot; the booking is persisted as {@code CONFIRMED}, a confirmation is
 * sent (Telegram when the phone is linked, SMS otherwise — {@code GuestMessageRouter},
 * user decision 2026-11-04), and the master is notified via the outbox.
 *
 * <p><b>Concurrency.</b> Double-booking is prevented by the exact mechanism the
 * regular {@code BookingService.doCreateBooking} uses: a per-master Postgres
 * advisory transaction lock ({@code bookingRepository.acquireAdvisoryLockWithTimeout}) is
 * acquired BEFORE the overlap check, so check + insert are atomic against a
 * concurrent guest booking for the same master+slot. A {@code DataIntegrityViolation}
 * on save is a final backstop mapped to 409.
 */
@Service
public class GuestBookingService {


    private final GuestTokenProvider guestTokenProvider;
    private final MasterRepository masterRepository;
    private final MasterServiceRepository masterServiceRepository;
    private final BookingRepository bookingRepository;
    private final AppointmentRepository appointmentRepository;
    private final SlotCalculationService slotCalculationService;
    private final NotificationOutboxService outboxService;
    private final BookingSmsDispatcher bookingSmsDispatcher;
    private final BookingSmsProperties smsProperties;
    private final SalonCatalogCacheEvictor salonCatalogCacheEvictor;
    private final VisitPlanner visitPlanner;
    /** The guest's public cancel link — shared with the STAFF walk-in path (phase 412). */
    private final GuestCancelUrlBuilder guestCancelUrlBuilder;
    /** Phase 435 — seals the minted cancel token so later guest SMS can link the guest's own page. */
    private final GuestCancelTokenCipher guestCancelTokenCipher;
    private final Clock kyivClock;
    // Phase 333 — see InAppNotificationService's class javadoc for why this is a separate seam from
    // outboxService, never called from it.
    private final InAppNotificationService inAppNotificationService;
    /** Phase 379 — 410 for a retired master slug on the miss path (availability, bookable-days, booking). */
    private final RetiredBookingSlugGuard retiredBookingSlugGuard;
    /** Phases 392/393 — {@code (salonSlug, masterId)} → bookable master for the salon-scoped guest routes. */
    private final SalonGuestMasterResolver salonGuestMasterResolver;
    /** Phase 393 audit — max 10 bookings per guest token (jti), shared by both create routes. */
    private final GuestTokenBookingCap guestTokenBookingCap;
    /** Phase 398 — refuses a create when the provider blocked the OTP-verified phone (BOOKING_UNAVAILABLE). */
    private final BookingBlockGuard bookingBlockGuard;
    /** Phase 407 D6 — the {@code telegram} block of the create response (read only; never issues a link token). */
    private final GuestTelegramLinkService guestTelegramLinkService;
    /**
     * B527 — resolves the CLIENT account that owns the OTP-verified phone (under the per-phone lock) so the booking is
     * created attached to it (CLI-62, GST-82).
     */
    private final ClientPhoneAttachService clientPhoneAttachService;
    /** The create transaction (replaces the former {@code @Transactional} on the two create methods, phase 407 audit). */
    private final TransactionTemplate bookingTx;
    private final ReviewAccountWall reviewAccountWall;

    public GuestBookingService(
            GuestTokenProvider guestTokenProvider,
            MasterRepository masterRepository,
            MasterServiceRepository masterServiceRepository,
            BookingRepository bookingRepository,
            AppointmentRepository appointmentRepository,
            SlotCalculationService slotCalculationService,
            NotificationOutboxService outboxService,
            BookingSmsDispatcher bookingSmsDispatcher,
            BookingSmsProperties smsProperties,
            SalonCatalogCacheEvictor salonCatalogCacheEvictor,
            VisitPlanner visitPlanner,
            GuestCancelUrlBuilder guestCancelUrlBuilder,
            GuestCancelTokenCipher guestCancelTokenCipher,
            Clock clock,
            InAppNotificationService inAppNotificationService,
            RetiredBookingSlugGuard retiredBookingSlugGuard,
            SalonGuestMasterResolver salonGuestMasterResolver,
            GuestTokenBookingCap guestTokenBookingCap,
            BookingBlockGuard bookingBlockGuard,
            GuestTelegramLinkService guestTelegramLinkService,
            ClientPhoneAttachService clientPhoneAttachService,
            PlatformTransactionManager transactionManager,
            ReviewAccountWall reviewAccountWall) {
        this.guestTokenProvider = guestTokenProvider;
        this.masterRepository = masterRepository;
        this.masterServiceRepository = masterServiceRepository;
        this.bookingRepository = bookingRepository;
        this.appointmentRepository = appointmentRepository;
        this.slotCalculationService = slotCalculationService;
        this.outboxService = outboxService;
        this.bookingSmsDispatcher = bookingSmsDispatcher;
        this.smsProperties = smsProperties;
        this.salonCatalogCacheEvictor = salonCatalogCacheEvictor;
        this.visitPlanner = visitPlanner;
        this.guestCancelUrlBuilder = guestCancelUrlBuilder;
        this.guestCancelTokenCipher = guestCancelTokenCipher;
        this.kyivClock = clock.withZone(TimeZones.KYIV);
        this.inAppNotificationService = inAppNotificationService;
        this.retiredBookingSlugGuard = retiredBookingSlugGuard;
        this.salonGuestMasterResolver = salonGuestMasterResolver;
        this.guestTokenBookingCap = guestTokenBookingCap;
        this.bookingBlockGuard = bookingBlockGuard;
        this.guestTelegramLinkService = guestTelegramLinkService;
        this.clientPhoneAttachService = clientPhoneAttachService;
        this.bookingTx = new TransactionTemplate(transactionManager);
        this.reviewAccountWall = reviewAccountWall;
    }

    /**
     * Public available-slot lookup for the guest booking page. Resolves the master
     * from the slug, validates the requested {@code date} is within
     * {@code [today, today + maxDaysAhead]} in Kyiv time, then delegates to
     * the cached {@link SlotCalculationService}. No auth required.
     *
     * @throws NotFoundException when the slug is unknown / master inactive (→ 404)
     * @throws BusinessException with 400 when the date is in the past or too far ahead
     */
    @Transactional(readOnly = true)
    public List<AvailableSlotResponse> availableSlots(String slug, LocalDate date, UUID serviceId) {
        UUID masterId = resolveMasterIdForDate(slug, date);
        return slotCalculationService.getAvailableSlots(masterId, date, serviceId);
    }

    /**
     * Multi-service single-visit available-slot lookup for the guest booking page (BE-7). Sizes each
     * candidate slot to the SUM of the ordered {@code serviceIds}' effective durations — one contiguous
     * back-to-back block — so the guest sees exactly the slots a multi-service visit can occupy. The
     * controller routes a single-element list to {@link #availableSlots(String, LocalDate, UUID)} (the
     * cached legacy overload), so this path only ever handles {@code N>1}. No auth required.
     */
    @Transactional(readOnly = true)
    public List<AvailableSlotResponse> availableSlots(String slug, LocalDate date, List<UUID> serviceIds) {
        UUID masterId = resolveMasterIdForDate(slug, date);
        return slotCalculationService.getAvailableSlots(masterId, date, serviceIds);
    }

    /**
     * Phase 392 — the salon-scoped twin of the two {@code availableSlots} overloads
     * ({@code GET /book/s/{slug}/masters/{masterId}/availability}): same guest window checked first, same slot
     * core and the same N=1 → cached single-service / N&gt;1 → summed-visit routing; only the master resolution
     * differs ({@link SalonGuestMasterResolver}: the master must be active in the active salon behind
     * {@code salonSlug}). A service the master does not perform is the core's own 404.
     */
    @Transactional(readOnly = true)
    public List<AvailableSlotResponse> salonAvailableSlots(
            String salonSlug, UUID masterId, LocalDate date, List<UUID> serviceIds) {
        assertWithinGuestWindow(date, LocalDate.now(kyivClock));
        UUID resolvedId = salonGuestMasterResolver.resolveBookableMasterId(salonSlug, masterId);
        return serviceIds.size() == 1
                ? slotCalculationService.getAvailableSlots(resolvedId, date, serviceIds.get(0))
                : slotCalculationService.getAvailableSlots(resolvedId, date, serviceIds);
    }

    /**
     * Shared date-window guard + slug→active-master resolution for both availability overloads. Validates
     * the requested {@code date} is within {@code [today, today + maxDaysAhead]} in Kyiv time.
     *
     * @throws NotFoundException when the slug is unknown / master inactive (→ 404)
     * @throws BusinessException with 400 when the date is in the past or too far ahead
     */
    private UUID resolveMasterIdForDate(String slug, LocalDate date) {
        assertWithinGuestWindow(date, LocalDate.now(kyivClock));
        return resolveBookableMasterId(slug);
    }

    /**
     * Phase 387 — per-date bookable flags for the public booking page's calendar
     * ({@code GET /api/v1/book/{slug}/bookable-days}), so the website greys out dates without free time
     * exactly as the app calendar does. Pure delegation to the app's own day-gate
     * ({@link SlotCalculationService#getBookableWorkingDays}) — no second day calculation — so a date is
     * {@code working = true} iff {@link #availableSlots} would return a non-empty list for it.
     *
     * <p>Guards, all BEFORE the slug lookup (a malformed range never costs a DB hit): both ends must sit in
     * the same guest window {@link #availableSlots} enforces per date ({@code [today, today +
     * maxDaysAhead]}, Kyiv), and {@code from <= to}. That also bounds the cache key space of the
     * reused {@code master-bookable-days} cache to that window; the core's own 63-date span cap still
     * applies on top. Unknown slug / inactive master or salon, and an unknown, foreign or inactive
     * service, are the same indistinguishable 404s as {@link #availableSlots}.
     *
     * <p>N=1 goes to the cached single-service overload, N>1 to the multi-service one (summed duration) —
     * the same routing {@code MasterController#getWorkingDays} uses, done here on another bean so the
     * {@code @Cacheable} proxy stays effective.
     */
    @Transactional(readOnly = true)
    public List<MasterWorkingDayResponse> bookableDays(
            String slug, LocalDate from, LocalDate to, List<UUID> serviceIds) {
        return bookableDaysOf(() -> resolveBookableMasterId(slug), from, to, serviceIds);
    }

    /**
     * Phase 392 — the salon-scoped twin of {@link #bookableDays}
     * ({@code GET /book/s/{slug}/masters/{masterId}/bookable-days}): identical guards (window + {@code from <= to},
     * before any DB read) and day-gate; the master resolves through {@link SalonGuestMasterResolver}.
     */
    @Transactional(readOnly = true)
    public List<MasterWorkingDayResponse> salonBookableDays(
            String salonSlug, UUID masterId, LocalDate from, LocalDate to, List<UUID> serviceIds) {
        return bookableDaysOf(
                () -> salonGuestMasterResolver.resolveBookableMasterId(salonSlug, masterId), from, to, serviceIds);
    }

    /** The shared body of both bookable-days routes; {@code masterIdResolver} runs only after the guards. */
    private List<MasterWorkingDayResponse> bookableDaysOf(
            Supplier<UUID> masterIdResolver, LocalDate from, LocalDate to, List<UUID> serviceIds) {
        LocalDate today = LocalDate.now(kyivClock);
        assertWithinGuestWindow(from, today);
        assertWithinGuestWindow(to, today);
        if (from.isAfter(to)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "from must not be after to");
        }
        UUID masterId = masterIdResolver.get();
        return serviceIds.size() == 1
                ? slotCalculationService.getBookableWorkingDays(masterId, from, to, serviceIds.get(0))
                : slotCalculationService.getBookableWorkingDays(masterId, from, to, serviceIds);
    }

    /** The guest date window shared by {@link #availableSlots} and {@link #bookableDays} (400 outside it). */
    private void assertWithinGuestWindow(LocalDate date, LocalDate today) {
        if (date.isBefore(today)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "date is in the past");
        }
        if (date.isAfter(today.plusDays(smsProperties.getMaxDaysAhead()))) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "date too far ahead");
        }
    }

    /**
     * Slug → bookable master id for the two guest slot reads (phase 387 audit, perf LOW): one scalar
     * statement instead of hydrating Master + User + Salon just to read the id. The visibility rule — active
     * master, salon active or none, attached user — lives in the finder's JPQL, a mirror of
     * {@code findByBookingSlugWithUser} (the SOLE enforcement point, see that finder); nothing is
     * re-checked here. Guarded by MasterRepositoryBookingSlugTest (real query).
     */
    private UUID resolveBookableMasterId(String slug) {
        return masterRepository.findBookableIdByBookingSlug(slug)
                .orElseThrow(() -> bookingPageNotFound(slug));
    }

    /**
     * Phase 379 D2 — the public-slug miss: 410 when the slug is a retired {@code kind} link
     * ({@link RetiredBookingSlugGuard}), otherwise the unchanged 404. Only ever reached after the live
     * resolver missed, so a valid link pays no extra query.
     */
    private NotFoundException bookingPageNotFound(String slug) {
        retiredBookingSlugGuard.throwGoneIfRetired(BookingLinkKind.MASTER, slug);
        return new NotFoundException("Booking page not found");
    }

    /**
     * Validates the guest token, resolves the master + service, atomically guards
     * the slot, persists an auto-confirmed LINK booking, then (after commit) sends
     * the confirmation SMS and evicts the slot cache. The master is notified via the
     * outbox within the transaction.
     *
     * @param bearerToken the raw {@code Authorization} header value (may include the
     *                    {@code Bearer } prefix); validated as a GUEST token
     * @throws JwtException     when the token is missing/expired/not a guest token (→ 401)
     * @throws NotFoundException when the slug or service is unknown (→ 404)
     * @throws BusinessException with 409 when the slot is taken
     */
    public GuestBookingResponse createGuestBooking(String bearerToken, String slug, GuestBookingRequest req) {
        // See resolveBookableMasterId: the liveness + salon-active rule lives in the finder's JPQL,
        // so no redundant .filter(Master::isActive) is applied on top of it.
        return createThenAttachTelegram(() -> createFor(bearerToken,
                () -> masterRepository.findByBookingSlugWithUser(slug).orElseThrow(() -> bookingPageNotFound(slug)),
                () -> bookingPageNotFound(slug), req));
    }

    /**
     * Phase 393 — the salon-scoped twin of {@link #createGuestBooking}
     * ({@code POST /book/s/{slug}/masters/{masterId}/booking}): the SAME body, guest token, lead-time/horizon,
     * consent, comment, schedule-fit gate, advisory lock, notifications and after-commit SMS + eviction — only the
     * master resolves through {@link SalonGuestMasterResolver} (active master of the active salon behind
     * {@code salonSlug}, no master booking slug involved).
     *
     * <p><b>One call per master.</b> A salon visit split across N masters is N calls, each its own transaction,
     * its own appointment / booking, cancel token, confirmation SMS and response. The website sends them
     * sequentially with the ONE guest token its single OTP verification returned: the guest token is a 30-minute
     * bearer, not single-use (it never was — see {@code GuestTokenProvider}), so reuse across the N calls needs
     * no new scope. It stays bounded by that TTL, the per-IP guest-booking bucket (10 / 15 min,
     * {@code AuthRateLimitFilter}) and — independent of the caller's IP — the per-token cap of 10 committed
     * bookings ({@link GuestTokenBookingCap}, phase 393 audit), all consumed by every call, master or salon route.
     */
    public GuestBookingResponse createSalonGuestBooking(
            String bearerToken, String salonSlug, UUID masterId, GuestBookingRequest req) {
        return createThenAttachTelegram(() -> createFor(bearerToken,
                () -> salonGuestMasterResolver.resolveBookableMaster(salonSlug, masterId),
                () -> new NotFoundException("Booking page not found"), req));
    }

    /**
     * Runs the create in ONE read-write transaction ({@link #bookingTx} — the same REQUIRED / rollback-on-unchecked
     * semantics the former method-level {@code @Transactional} had), then — after it committed — attaches the phase 407
     * D6 {@code telegram} block. The link-state read is outside the booking transaction on purpose (407 audit): it
     * never extends the booking's lock span and can never roll the booking back; a failed read degrades to
     * {@code UNAVAILABLE} inside {@link GuestTelegramLinkService#availabilityForPhone}. The link token itself is issued
     * lazily by {@code POST /book/telegram/link-token}, never here.
     */
    private GuestBookingResponse createThenAttachTelegram(Supplier<CreatedGuestBooking> create) {
        CreatedGuestBooking created = Objects.requireNonNull(bookingTx.execute(status -> create.get()));
        if (created.attached()) {
            // B527 (GST-82): an attached booking follows the registered-client path — no SMS, no Telegram. The
            // availability read is skipped (never offer a Telegram link for a phone that is a client account's).
            return created.response().withTelegram(TelegramAvailability.UNAVAILABLE);
        }
        return created.response().withTelegram(guestTelegramLinkService.availabilityForPhone(created.guestPhone()));
    }

    /**
     * The committed create result plus the OTP-verified phone the D6 read needs and whether the booking was attached to
     * a client account (B527); never leaves this class.
     */
    private record CreatedGuestBooking(GuestBookingResponse response, String guestPhone, boolean attached) {
        @Override
        public String toString() {
            return "CreatedGuestBooking[response=" + response + ", guestPhone=<redacted>, attached=" + attached + "]";
        }
    }

    /**
     * The shared create body of both guest routes. Order is load-bearing: token (401) → per-token booking cap
     * (429, phase 393 audit — reserved here, released if this transaction rolls back) → start-time window (400) →
     * master resolution (404/410) → provider block (409 BOOKING_UNAVAILABLE, phase 398) → service / slot checks.
     * {@code masterResolver} runs inside this transaction, so the returned master stays managed.
     */
    private CreatedGuestBooking createFor(
            String bearerToken, Supplier<Master> masterResolver, Supplier<NotFoundException> unknownLink,
            GuestBookingRequest req) {
        GuestTokenProvider.GuestTokenClaims guest = extractGuestClaims(bearerToken);
        guestTokenBookingCap.reserve(guest);
        String guestPhone = guest.phone();

        // MEDIUM-fix (Phase 13.3): enforce the SAME lead-time floor + max-window cap as the
        // authenticated BookingService path. The DTO's @Future alone permitted a CONFIRMED
        // guest booking for now+1min or now+5y. Fail-fast before any DB lookup or SMS.
        // kyivClock and the injected clock share an Instant, so the zone is irrelevant here.
        BookingStartsAtValidator.validate(req.startsAt(), kyivClock, smsProperties.getMaxDaysAhead());

        Master master = masterResolver.get();
        // B590 (GST-90) — a review provider's booking link is dead for everyone. The in-memory registry that hides the
        // link at the web layer lags a freshly minted / regenerated slug by up to its refresh interval; this DB-truth
        // check closes that gap before any account lookup, lock, row or side effect (the cap reserved above is
        // released by this transaction's rollback). Same answer as an unknown link.
        if (reviewAccountWall.isReviewProvider(master)) {
            throw unknownLink.get();
        }
        // B527 (CLI-62, GST-82) — the per-phone lock, then the CLIENT account that owns this verified phone, if any.
        // Taken here so a verification racing this create either sees this row (and attaches it) or committed first
        // (and this lookup sees the account). Lock order phone -> master: no master lock is taken before this point.
        // B589 (CLI-103, GST-89) — a review provider's guest is never attached by phone: no lookup, stays a plain guest.
        User account = clientPhoneAttachService.lockAndFindAccount(guestPhone).orElse(null);
        // Phase 398 D2 — provider block gate on the phone the guest token proves (never request-body data); scope
        // from the TARGET master. At create, not OTP verify: verify carries no provider context and would turn
        // into a "blocked anywhere?" probe. Before every slot check, lock and side effect; the per-token cap
        // reserved above is released by this transaction's rollback. B527 D7: an attached person is refused when
        // EITHER the account (or its verified-phone hash) OR the guest phone hash is blocked (MOD-29).
        if (account != null) {
            bookingBlockGuard.requireClientMayBook(master, account);
        }
        bookingBlockGuard.requireGuestMayBook(master, guestPhone);

        // BE-7: a masterServiceIds list (even a single element) is a multi-service VISIT — ONE Appointment
        // header + N chained CONFIRMED bookings sharing one cancel token and one reminder. A legacy
        // serviceId-only request keeps the byte-for-byte single-booking path (appointment_id NULL). Exactly
        // one of the two must be supplied; the DTO cannot express that XOR, so it is enforced here.
        GuestBookingResponse response;
        if (req.masterServiceIds() != null && !req.masterServiceIds().isEmpty()) {
            response = createGuestVisit(master, req, req.masterServiceIds(), guestPhone, account);
        } else if (req.serviceId() == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "serviceId or masterServiceIds is required");
        } else {
            response = createSingleServiceBooking(master, req, guestPhone, account);
        }
        // Phase 407 D6 — the telegram block is attached after commit by createThenAttachTelegram.
        return new CreatedGuestBooking(response, guestPhone, account != null);
    }

    /**
     * Legacy single-service guest booking (byte-for-byte unchanged from Phase 13.3): resolves the one
     * service, persists a CONFIRMED LINK {@code Booking} with {@code appointment_id} NULL, notifies the
     * master, and — after commit — sends the confirmation SMS and evicts the slot caches.
     */
    private GuestBookingResponse createSingleServiceBooking(
            Master master, GuestBookingRequest req, String guestPhone, User account) {
        // findByMasterIdAndIdWithGraph filters WHERE ms.master.id = :masterId, so an
        // empty result means the service does not belong to this master (or does not
        // exist) — this IS the service-ownership check.
        MasterServiceAssignment msa = masterServiceRepository
                .findByMasterIdAndIdWithGraph(master.getId(), req.serviceId())
                // Active assignment AND active definition (a deactivated definition does not cascade).
                .filter(ServiceBookability::isBookable)
                .orElseThrow(() -> new NotFoundException("Service not available for this master"));

        // SCHEDULE-FIT GATE (2026-08-11 HIGH) — the guest/LINK counterpart of the gate in
        // BookingService#doCreateBooking, and deliberately NOT weaker: this endpoint is permitAll, so it
        // is the EASIEST of the three create paths to hand a hand-crafted off-schedule start. Until this
        // line the LINK path enforced only BookingStartsAtValidator (lead time + horizon) and the
        // overlap check in persistBooking, so a guest could book a day-off or a lunch-break minute and
        // land CONFIRMED on the master's calendar with a confirmation SMS. Same oracle the public
        // availability endpoint (#availableSlots, just above) already serves to this very caller — so the
        // page now accepts exactly what it offers. Run BEFORE the advisory lock in persistBooking.
        // `msa` is handed through so the gate does not re-issue the findByMasterIdAndIdWithGraph resolved
        // immediately above (Perf MEDIUM, 2026-08-11) — same persistence context, same instance.
        BookingSlotAvailabilityGuard.assertStartsOnAvailableSlot(
                slotCalculationService, master.getId(), msa.getId(), msa, req.startsAt());

        Booking saved = persistBooking(master, msa, req, guestPhone, account);

        outboxService.enqueueNewBooking(saved.getId());
        enqueueAttachedClientReceipt(account, saved);
        // Phase 333, matrix row 1 — provider set (owner + admins + performing master); the guest has
        // no user account, so there is no actor to exclude (null is a safe Set#remove no-op). `saved`
        // carries the real `master`/`salon` instances persistBooking built — never reloaded
        // (audit-fix cycle 1, finding 1).
        inAppNotificationService.notifyBookingEvent(InAppNotificationType.BOOKING_CREATED, saved, null);

        String cancelUrl = guestCancelUrlBuilder.build(saved.getCancelToken());
        registerAfterCommit(master, saved, account == null ? guestPhone : null, cancelUrl);

        return buildResponse(master, msa, saved, cancelUrl, account != null);
    }

    /**
     * Guest multi-service single-visit create (BE-7) — the LINK counterpart of {@code AppointmentService}.
     * Plans the chained items via the SHARED {@link VisitPlanner} (identical price/duration freeze,
     * D4 buffer policy, Σ-cap and contiguity the APP path uses), guards the whole visit span under the
     * per-master advisory lock (fused 3s timeout; NO client lock — a guest has no account to key one on),
     * then persists ONE guest {@link Appointment} header (source LINK, {@code client_id} NULL, guest
     * identity, one cancel token) plus N chained CONFIRMED {@link Booking} items atomically. Exactly ONE
     * new-visit notification is enqueued; after commit ONE confirmation SMS is sent and the availability
     * caches are evicted for every day/service the visit touches.
     *
     * <p><b>Per-item cancel tokens.</b> Each child booking is created via {@link Booking#guestBooking}
     * and therefore carries its OWN random cancel token — required because {@code chk_bookings_guest_fields}
     * (V91) mandates a non-null token on every CONFIRMED LINK row. Those per-item tokens are never
     * surfaced; the guest holds only the visit-level token on the header, which cancels ALL items.
     */
    private GuestBookingResponse createGuestVisit(
            Master master, GuestBookingRequest req, List<UUID> serviceIds, String guestPhone, User account) {
        OffsetDateTime firstStart = req.startsAt();
        List<VisitPlanner.PlannedItem> items = visitPlanner.planChainedItems(master, serviceIds, firstStart);
        OffsetDateTime lastEnd = items.get(items.size() - 1).endsAt();

        // SCHEDULE-FIT GATE (2026-08-11 HIGH) — identical to the APP visit-create gate
        // (AppointmentService#doCreateAppointment): the BE-2 N-service overload over the ordered
        // serviceIds, never N per-item checks (each leg can fit alone while the CHAIN overruns the
        // working window). Runs AFTER planChainedItems (unknown/foreign/inactive service still 404s
        // first) and BEFORE the advisory lock, so an off-schedule guest request never contends for it.
        // planChainedItems' OWN assignments are handed through (Perf MEDIUM, 2026-08-11) so the gate does
        // not re-run findByMasterIdAndIdWithGraph once per chained service — identical to the APP path.
        BookingSlotAvailabilityGuard.assertVisitStartsOnAvailableSlot(
                slotCalculationService, master.getId(), serviceIds,
                VisitPlanner.assignmentsOf(items), firstStart);

        // Per-master advisory lock BEFORE the overlap check — same fused-timeout mechanism the single
        // guest path uses (this endpoint is permitAll, so the 3s lock_timeout bounds the wait against the
        // advisory-lock DoS class). No client lock: a guest has no account to serialize on.
        //
        // ONE span overlap check over [firstStart, lastEnd): the chained items are contiguous by
        // construction, so their union equals the span (identical rationale to AppointmentService). The
        // per-row no_overlapping_bookings GIST EXCLUDE still backstops each insert (the catch below → 409).
        BookingSlotLockGuard.lockMasterAndAssertFree(
                bookingRepository, master.getId(), firstStart, lastEnd);

        GuestCancelToken cancelToken = GuestCancelToken.generate();
        // ONE consent instance for the header and every child: identical values by construction.
        GuestConsent consent = consentOf(req);
        Appointment appointment = Appointment.guestAppointment(
                master.getSalon(), req.name(), req.surname(), guestPhone, cancelToken, consent,
                BookingComments.normalize(req.clientComment()));
        if (account != null) {
            // B527 (CLI-62): the header and EVERY row of the visit attach together (one phone, one account).
            clientPhoneAttachService.attachNew(account, appointment);
        }

        List<Booking> children = new ArrayList<>(items.size());
        for (VisitPlanner.PlannedItem item : items) {
            Booking child = Booking.guestBooking(
                    master, item.masterService(), master.getSalon(),
                    item.startsAt(), item.endsAt(), item.price(), item.priceMax(),
                    item.duration(), item.buffer(), req.name(), req.surname(), guestPhone, consent);
            child.setAppointment(appointment);
            if (account != null) {
                clientPhoneAttachService.attachNew(account, child);
            }
            children.add(child);
        }

        List<Booking> saved;
        try {
            // The header is saved first so bookings.appointment_id resolves; the flush makes the EXCLUDE
            // constraint authoritative — an overlapping chain rolls the whole visit back (atomic).
            appointmentRepository.save(appointment);
            // Phase 435 — only the header's token is ever linked; the per-item child tokens stay hash-only (dead).
            // Audit-fix: sealed once persist assigned the header id (AES-GCM associated data "appointments:<id>").
            appointment.attachSealedCancelToken(guestCancelTokenCipher.seal(
                    cancelToken, GuestCancelTokenCipher.Row.appointment(appointment.getId())));
            saved = bookingRepository.saveAll(children);
            bookingRepository.flush();
        } catch (DataIntegrityViolationException e) {
            throw new BusinessException(HttpStatus.CONFLICT, "Slot not available");
        }

        // EXACTLY ONE new-visit notification (referencing the first item — never one per service).
        outboxService.enqueueNewBooking(saved.get(0).getId());
        enqueueAttachedClientReceipt(account, saved.get(0));
        // Phase 333, matrix row 1 — provider set; no actor (guest, no user account). `saved.get(0)`
        // carries the real `master`/`salon` instances built above — never reloaded (audit-fix
        // cycle 1, finding 1).
        inAppNotificationService.notifyVisitEvent(
                InAppNotificationType.BOOKING_CREATED, appointment.getId(), saved.get(0), null);

        String cancelUrl = guestCancelUrlBuilder.build(cancelToken);
        registerVisitAfterCommit(master, saved.get(0), account == null ? guestPhone : null, cancelUrl);
        return buildVisitResponse(master, appointment, saved.get(0), items, cancelUrl, account != null);
    }

    /**
     * B527 (NTF-67, NTF-D15) — a LINK booking attached to a CLIENT account gets the registered client's receipt: the
     * same client-facing {@code STATUS_CHANGED} row an APP create enqueues ({@code BookingService#doCreateBooking}), whose
     * drain sends «Бронювання підтверджено» + .ics. Only to a confirmed email; once per visit (keyed to the first item).
     * An account-less guest gets no row — its drain branch is a no-op for CONFIRMED anyway.
     */
    private void enqueueAttachedClientReceipt(@Nullable User account, Booking firstItem) {
        if (account != null && account.hasConfirmedEmail()) {
            outboxService.enqueueStatusChanged(firstItem.getId());
        }
    }

    private GuestTokenProvider.GuestTokenClaims extractGuestClaims(String bearerToken) {
        if (bearerToken == null || bearerToken.isBlank()) {
            throw new io.jsonwebtoken.security.SignatureException("Missing guest token");
        }
        String token = bearerToken.startsWith("Bearer ") ? bearerToken.substring(7).trim() : bearerToken.trim();
        return guestTokenProvider.validateClaims(token);
    }

    /**
     * Persists the guest booking under the per-master advisory lock.
     *
     * <p><b>Lock-wait bound.</b> {@link BookingRepository#acquireAdvisoryLockWithTimeout(UUID)}
     * fuses {@code set_config('lock_timeout', '3s', true)} (transaction-scoped, equivalent to
     * {@code SET LOCAL}) into the SAME statement/round-trip as the master advisory-lock
     * acquisition, so the wait is bounded to 3s instead of blocking indefinitely — one round
     * trip instead of two. This closes the same advisory-lock DoS class documented on
     * {@link BookingRepository#acquireAdvisoryLockWithTimeout(UUID)}: this endpoint
     * ({@code POST /api/v1/book/{slug}/booking}) is {@code permitAll}, gated only by a
     * non-IP-bound guest JWT and a per-IP rate limit, so a replayed guest token fired
     * concurrently from multiple source IPs would otherwise be able to park unbounded Hikari
     * connections on the same master's advisory lock.
     */
    private Booking persistBooking(Master master, MasterServiceAssignment msa,
                                   GuestBookingRequest req, String guestPhone, User account) {
        ServiceDefinition def = msa.getServiceDefinition();
        BigDecimal price = msa.getPriceOverride() != null ? msa.getPriceOverride() : def.getBasePrice();
        int duration = msa.getDurationOverrideMinutes() != null
                ? msa.getDurationOverrideMinutes() : def.getBaseDurationMinutes();
        int buffer = def.getBufferMinutesAfter();
        OffsetDateTime startsAt = req.startsAt();
        OffsetDateTime endsAt = startsAt.plusMinutes((long) duration + buffer);

        // Per-master advisory lock BEFORE the overlap check — same mechanism as
        // BookingService.doCreateBooking, so check + insert are atomic (no TOCTOU race).
        // acquireAdvisoryLockWithTimeout() bounds this wait to 3s in the same round trip
        // (see class-level Javadoc above).
        //
        // Extracted to BookingSlotLockGuard in Phase 22.2 so the STAFF create path could reuse this
        // lock/overlap/save sequence instead of becoming a third copy of it. Byte-for-byte the same
        // repository calls, the same 409 message and the same DataIntegrityViolationException
        // translation this method has always made — see that class's Javadoc.
        BookingSlotLockGuard.lockMasterAndAssertFree(
                bookingRepository, master.getId(), startsAt, endsAt);

        // Freeze the RANGE ceiling beside the floor (V119), by the same rule and at the same
        // moment as the registered-client path (BookingService#doCreateBooking). Null = single
        // price. A LINK booking must be as immune to a later service edit as an APP one.
        Booking booking = Booking.guestBooking(
                master, msa, master.getSalon(), startsAt, endsAt,
                price, BookingPriceRange.resolveCeiling(msa),
                duration, buffer, req.name(), req.surname(), guestPhone, consentOf(req),
                BookingComments.normalize(req.clientComment()));
        if (account != null) {
            clientPhoneAttachService.attachNew(account, booking);
        }
        Booking saved = BookingSlotLockGuard.saveOrConflict(bookingRepository, booking);
        // Phase 435 — the reversible copy beside the hash (V230), so later guest SMS can link this booking's page.
        // Audit-fix: sealed AFTER the persist, because the AES-GCM associated data is the row id ("bookings:<id>"),
        // which Hibernate assigns at persist; the managed entity writes it at commit.
        saved.attachSealedCancelToken(guestCancelTokenCipher.seal(
                saved.getCancelToken(), GuestCancelTokenCipher.Row.booking(saved.getId())));
        return saved;
    }

    /**
     * Phase 381 — the guest's privacy consent for the row(s) being created: the policy version the
     * boundary validated ({@code @AssertTrue privacyAccepted} + format-checked version) stamped with the
     * SERVER clock, never a client-supplied time. The values are persisted only — never logged.
     */
    private GuestConsent consentOf(GuestBookingRequest req) {
        return new GuestConsent(kyivClock.instant(), req.privacyPolicyVersion());
    }

    /** {@code smsPhone} is {@code null} for an attached booking (B527 GST-82): eviction only, no SMS / Telegram. */
    private void registerAfterCommit(Master master, Booking saved, String typedPhone, String cancelUrl) {
        // B589 (GST-89) — a review provider's guest gets no SMS / Telegram. Decided in the transaction (the owner flag is lazy).
        boolean reviewProvider = reviewAccountWall.isReviewProvider(master);
        String smsPhone = reviewProvider ? null : typedPhone;
        String smsText = smsPhone == null ? null : buildConfirmationSms(saved, cancelUrl);
        // Capture the salon id inside the transaction (before the afterCommit callback runs) —
        // null for an independent master (no salon catalogue entry).
        UUID salonId = saved.getSalon() != null ? saved.getSalon().getId() : null;
        Runnable task = () -> {
            // EVICTION FIRST, SEND SECOND — the order is load-bearing (perf MEDIUM, 2026-08-18).
            // Both statements share one runnable, so putting the Turbosms round trip in front made
            // a provider brown-out (up to the 5 s read cap, 3 s more on connect) delay a
            // correctness-critical evict by that whole time, during which parallel readers can
            // repopulate — and keep serving for the 60 s TTL — a slot this booking just consumed.
            // The evict is in-memory and cannot block; the send could and did. The send is now a
            // non-blocking hand-off to BookingSmsDispatcher, so the delay is gone at the source —
            // but the ORDER stays as documented, because a future inline send here would silently
            // restore the whole defect. Do not swap them back.
            //
            // A new guest booking changed occupancy → evict the master's availability caches by
            // master prefix. Not per (date, service): the booked time bounds the slots offered for
            // EVERY service this master performs that day, not only the booked one.
            slotCalculationService.evictMasterAvailabilityCaches(master.getId());
            // A flipped verdict can add/remove a service from the salon catalogue (perf/security #2).
            if (salonId != null) {
                salonCatalogCacheEvictor.evictCatalogOnly(salonId);
            }
            if (smsPhone != null) {
                bookingSmsDispatcher.dispatch(
                        BookingSmsDispatcher.Kind.GUEST_CONFIRMATION, reviewProvider, smsPhone, smsText);
            }
        };
        BookingAfterCommit.run(task);
    }

    /**
     * After-commit side-effects for a guest VISIT create (BE-7): ONE confirmation SMS (the visit start,
     * reusing the single-service template) plus availability-cache eviction — reusing the
     * exact single-service eviction hook so a parallel reader cannot repopulate stale data mid-write.
     * The visit occupies a contiguous block of the master's time, so the by-master sweep in
     * {@link SlotCalculationService#evictMasterAvailabilityCaches} subsumes the per-{@code (date,
     * service)} key set this method used to enumerate; the salon catalogue is evicted once.
     */
    private void registerVisitAfterCommit(Master master, Booking firstSaved, String typedPhone,
                                          String cancelUrl) {
        // B589 (GST-89) — see registerAfterCommit.
        boolean reviewProvider = reviewAccountWall.isReviewProvider(master);
        String smsPhone = reviewProvider ? null : typedPhone;
        String smsText = smsPhone == null ? null : buildConfirmationSms(firstSaved, cancelUrl);
        UUID salonId = master.getSalon() != null ? master.getSalon().getId() : null;
        Runnable task = () -> {
            // Eviction first, send second — see registerAfterCommit for why this order is
            // load-bearing and must not be swapped back.
            slotCalculationService.evictMasterAvailabilityCaches(master.getId());
            if (salonId != null) {
                salonCatalogCacheEvictor.evictCatalogOnly(salonId);
            }
            if (smsPhone != null) {
                bookingSmsDispatcher.dispatch(
                        BookingSmsDispatcher.Kind.GUEST_CONFIRMATION, reviewProvider, smsPhone, smsText);
            }
        };
        BookingAfterCommit.run(task);
    }

    /**
     * Renders the guest confirmation SMS in ONE pass over the template — see
     * {@link Placeholders#format}.
     *
     * <p>Chained {@link String#replace} was a template-injection vector here: {@code {serviceName}}
     * was substituted BEFORE {@code {date}}, {@code {time}} and {@code {cancelUrl}}, so each later
     * {@code replace} re-scanned the service name it had just written in. A provider who named a
     * service {@code "Манікюр {cancelUrl}"} therefore got the guest's one-time cancellation link
     * expanded a second time, in a position of their choosing, inside a message the guest reads as
     * platform copy — and with {@code {date}}/{@code {time}} could rearrange the layout around it.
     * A single pass copies substituted values out verbatim, so data can never become markup.
     *
     * <p><b>Phase 435 — no service name</b> (user decision 2026-11-04): the copy is date/time, master
     * and cancel link only, so a visit's «та ще N послуг(и)» phrase is gone with it. A SALON booking uses the
     * salon variant, which also names the salon (flattened to one line — provider text).
     */
    private String buildConfirmationSms(Booking saved, String cancelUrl) {
        // Phase 435 follow-up: the shared renderer (also the walk-in SMS and the Telegram details) — provider text
        // via GuestSmsProviderText, the «Адреса: … (note)» line from GuestVisitAddress. `saved` carries `master`.
        BookingSmsProperties.Sms sms = smsProperties.getSms();
        return GuestConfirmationSmsText.render(sms.getConfirmationSalon(), sms.getConfirmation(), saved, cancelUrl);
    }

    private GuestBookingResponse buildResponse(Master master, MasterServiceAssignment msa,
                                               Booking saved, String cancelUrl, boolean attached) {
        return new GuestBookingResponse(
                saved.getId(),
                null,
                saved.getStartsAt(),
                masterName(master),
                msa.getServiceDefinition().getName(),
                saved.getDurationMinutesAtBooking(),
                cancelUrl,
                null,
                attached);
    }

    /**
     * Visit response (BE-7): {@code appointmentId} identifies the visit, {@code bookingId} is its first
     * chained item, {@code serviceName} the first service, and {@code durationMinutes} the SUM of the
     * item service durations (buffers excluded — same meaning as the single path's field). The
     * visit-level cancel token is embedded in {@code cancelUrl}.
     */
    private GuestBookingResponse buildVisitResponse(Master master, Appointment appointment,
                                                    Booking firstSaved, List<VisitPlanner.PlannedItem> items,
                                                    String cancelUrl, boolean attached) {
        int totalDuration = items.stream().mapToInt(VisitPlanner.PlannedItem::duration).sum();
        return new GuestBookingResponse(
                firstSaved.getId(),
                appointment.getId(),
                firstSaved.getStartsAt(),
                masterName(master),
                items.get(0).masterService().getServiceDefinition().getName(),
                totalDuration,
                cancelUrl,
                null,
                attached);
    }

    // V157 / phase 294 D3: displayFirstName()/displayLastName(), never getUser().getFirstName().
    // A detached master (staff account hard-deleted, historical stub kept) has no user row, so the
    // old two-line walk NPEs; the accessors fall back to the name snapshot taken at detach time.
    // Still null-safe on either half — users.first_name / users.last_name are both nullable.
    private static String masterName(Master master) {
        String firstName = master.displayFirstName();
        String lastName = master.displayLastName();
        String first = firstName == null ? "" : firstName.trim();
        String last = lastName == null ? "" : lastName.trim();
        return (first + " " + last).trim();
    }
}
