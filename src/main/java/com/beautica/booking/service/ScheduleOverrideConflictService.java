package com.beautica.booking.service;

import com.beautica.booking.dto.AppointmentProviderNoteRequest;
import com.beautica.booking.dto.StatusUpdateRequest;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.enums.CancellationReason;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.booking.repository.OverrideConflictCandidate;
import com.beautica.common.TimeZones;
import com.beautica.common.cache.MasterCachePrefixEvictor;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ScheduleOverrideDeclineBudgetExceededException;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.ExtraHoursConflictQueryRequest;
import com.beautica.master.dto.ExtraHoursDto;
import com.beautica.master.dto.ExtraHoursRequest;
import com.beautica.master.dto.ExtraHoursResponse;
import com.beautica.master.dto.OverrideConflictPreviewResponse;
import com.beautica.master.dto.OverrideConflictResponse;
import com.beautica.master.dto.ScheduleOverrideRequest;
import com.beautica.master.dto.ScheduleOverrideResponse;
import com.beautica.master.dto.WeeklyScheduleRequest;
import com.beautica.master.dto.WeeklyScheduleResponse;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.ScheduleExceptionKind;
import com.beautica.master.entity.ScheduleExtraHours;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.master.service.ExtraHoursMerger;
import com.beautica.master.service.ExtraHoursMerger.AvailableDay;
import com.beautica.master.service.MasterScheduleService;
import com.beautica.master.service.ScheduleConflictCalculator;
import com.beautica.master.service.ScheduleDateMath;
import com.beautica.master.service.ScheduleExtraHoursService;
import com.beautica.master.service.ScheduleExtraHoursService.ExtraHoursChange;
import com.beautica.master.service.ScheduleExtraHoursService.ReplacePlan;
import com.beautica.master.entity.Master;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.inapp.service.InAppNotificationService;
import com.beautica.notification.inapp.service.InAppNotificationService.BookingEventTarget;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Resolves the booking-conflict side of the 2026-07-26 "schedule override over existing bookings"
 * design: reverses {@code MasterScheduleService}'s former OQ-1 ("always allowed — never blocked by,
 * nor mutating, existing bookings") for {@code PUT /api/v1/masters/{masterId}/overrides/{date}}, and
 * backs the read-only preview {@code POST /api/v1/masters/{masterId}/overrides/conflicts}.
 *
 * <p><b>Why this lives in {@code booking.service}, not {@code master.service}.</b> The conflict
 * PREDICATE itself is the dependency-free {@link ScheduleConflictCalculator} in
 * {@code master.service} (independently unit-testable, per the design's own guidance). This class is
 * the Spring-wired orchestrator around it, and it needs {@link BookingRepository} plus the existing
 * decline paths ({@link BookingService#declineBooking}, {@link AppointmentTransitionService
 * #declineAppointmentItem}) — both {@code booking.service} concerns. Placing it here (rather than
 * adding those dependencies to {@code MasterScheduleService}) also avoids a circular Spring bean
 * graph: {@link SlotCalculationService} and {@link AppointmentTransitionService} already depend on
 * {@link MasterScheduleService}, so the reverse edge (master → booking) would cycle back through
 * either of them. {@code booking} depending on {@code master.service}'s public API — the existing,
 * established direction ({@link SlotCalculationService}, {@link BookingService} already do it) — is
 * the only edge that cannot cycle.
 *
 * <p><b>No new transition logic (locked design constraint).</b> Every actual status change is made
 * by an existing, already-audited method: standalone conflicting bookings are declined via
 * {@link BookingService#declineBookingForBatch} (the same mutation {@link BookingService#declineBooking}
 * runs, minus its own per-call cache eviction — see the perf note below); an appointment-child
 * conflict group is declined via {@link AppointmentTransitionService#declineAppointmentItems} (which
 * owns the appointments-before-bookings lock order and the "collapse the header only when the last
 * CONFIRMED child goes" invariant, batched over every conflicting sibling of one visit). This class
 * only decides WHICH bookings conflict and WHICH of those two paths each one takes.
 *
 * <p><b>Perf (2026-07-26 audit, findings 1 &amp; 3).</b> {@link #declineConflicts} groups conflicting
 * candidates by {@code appointmentId} BEFORE declining, so K conflicting siblings of the SAME
 * appointment are declined through ONE {@code declineAppointmentItems} call (one authz check, one
 * item-list load, one header lock, one collapse) instead of K separate
 * {@code declineAppointmentItem} calls — each of which used to reload the whole visit item list,
 * an O(K²) row-read pattern for one appointment. Both decline paths additionally skip their own
 * per-call cache eviction for this write ({@code evictAfterCommit = false} /
 * {@code declineBookingForBatch}); this class registers exactly ONE combined after-commit eviction
 * for the whole write (see {@link #registerMasterCalendarEviction}) instead of one redundant scan
 * PER declined booking — the {@code available-slots}/{@code master-service-bookable}/
 * {@code master-bookable-days}/{@code master-working-days}/{@code master-usable-schedule} caches are
 * already evicted once, by master prefix, from {@code MasterScheduleService#upsertOverride}'s own
 * {@code evictSlotsAfterCommit} a few lines above in the SAME transaction — the only eviction this
 * class still owns is {@code master-calendar} (booking-list caches), which that call does not cover.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ScheduleOverrideConflictService {

    /**
     * Abuse backstop on conflicts declined in a SINGLE write (backend-security audit finding 5b) —
     * NOT a normal-operation limit. The write path is single-date/single-master by construction (only
     * the read-only preview spans a range), so a legitimate busy day realistically has ≤ ~50
     * conflicts; 100 is a generous ceiling that only ever rejects a runaway/malicious request (e.g. a
     * compromised SALON_OWNER looping a DAY_OFF override to mass-cancel every booking they own in one
     * write).
     *
     * <p><b>Also bounds outbound messages (phase 474, D3).</b> Every declined booking is notified
     * exactly like a provider decline (registered client feed + push + e-mail once per visit; guest fixed-text
     * GST-41 SMS/Telegram once per declined service — phase 478, GST-75), so this cap is also the per-write ceiling on guest
     * messages. The copy is fixed (no note — SCH-D07), a booking can be declined only once (terminal),
     * and the aggregate decline budget ({@code RateLimitConfig#scheduleOverrideDeclineBudgetCapacity})
     * and the booking-SMS gate (NTF-18) still apply on top. Per-guest limits differ by source: walk-in
     * guests: per-phone budget charged once per visit; LINK guests: OTP-verified, one message per booking.
     *
     * <p>{@code public} (not {@code private}) for two reasons: {@code ScheduleOverrideConflictServiceTest}
     * pins the CRITICAL "aggregate decline-budget capacity must exceed this constant" invariant
     * (security audit finding 1) directly against this value, rather than a hand-copied literal that
     * could silently drift out of sync; and {@link com.beautica.config.RateLimitConfig}'s own
     * {@code @PostConstruct} boot-time guard on {@code scheduleOverrideDeclineBudgetCapacity}
     * references it cross-package for the same reason — see that guard's javadoc.
     */
    public static final int MAX_CONFLICTS_PER_WRITE = 100;

    /**
     * Result cap for the read-only preview (perf finding 4) — a range up to 366 days could otherwise
     * return an unbounded list. 500 is generous relative to the write path's 100-conflict abuse cap
     * (this is a READ, so a wider ceiling costs nothing but response size) while still bounding
     * payload size; {@link OverrideConflictPreviewResponse#truncated()} tells the caller there is
     * more rather than silently dropping rows past the cap.
     */
    private static final int MAX_PREVIEW_RESULTS = 500;

    /**
     * Hard cap on the RAW candidate rows {@link #loadCandidates} will ever pull from the DB for one
     * call, independent of {@link #MAX_PREVIEW_RESULTS} (backend-perf audit finding 3, 2026-07-26
     * re-audit). Without this, a range up to 366 days ({@code ScheduleDateMath}'s own cap) would let
     * {@link #previewConflicts} load EVERY {@code CONFIRMED} booking the master has in that whole
     * span into a {@code List} before the conflict predicate — and the {@code MAX_PREVIEW_RESULTS}
     * cap — ever run, so memory/row count scaled with the master's total confirmed-booking volume,
     * not with actual conflicts.
     *
     * <p>5000 is deliberately far above {@code MAX_PREVIEW_RESULTS} (this caps the SCAN, not the
     * response) and far above what one master could realistically accrue as CONFIRMED future
     * bookings even across the widest allowed range — so it is never expected to bind for legitimate
     * traffic; it exists purely to bound the pathological case. The single-date write path
     * ({@link #findConflictsForDate}) shares this same cap for code-path symmetry (one
     * {@link #loadCandidates}, never a non-capped variant alongside it — Anti-Bug §E-1) but can never
     * actually hit it: one calendar day cannot physically contain thousands of non-overlapping
     * bookings for one master.
     */
    static final int MAX_CANDIDATES_SCANNED = 5000;

    /**
     * {@code Retry-After} for {@link ScheduleOverrideDeclineBudgetExceededException} — matches the
     * 1-hour window of {@code RateLimitConfig#scheduleOverrideDeclineBudgetBuckets} (security audit
     * finding 1). Mirrors the fixed-value-matching-the-refill-window convention every bucket in
     * {@code BookingRateLimitFilter} already uses (e.g. {@code SCHEDULE_OVERRIDE_RETRY_AFTER_SECONDS}),
     * rather than computing a dynamic estimate from Bucket4j's refill state.
     */
    private static final long DECLINE_BUDGET_RETRY_AFTER_SECONDS = Duration.ofHours(1).toSeconds();

    private final BookingRepository bookingRepository;
    private final BookingService bookingService;
    private final AppointmentTransitionService appointmentTransitionService;
    private final MasterScheduleService masterScheduleService;
    private final InAppNotificationService inAppNotificationService;
    private final MasterCachePrefixEvictor cachePrefixEvictor;
    private final ScheduleDateMath dateMath;
    private final Clock clock;

    /**
     * Aggregate per-actor decline-count budget (security audit finding 1, MEDIUM) — see
     * {@code RateLimitConfig#scheduleOverrideDeclineBudgetCapacity}'s javadoc for the full sizing
     * arithmetic. Consumed directly here (not by a servlet filter) because the token cost — the
     * actual conflict count — is only known INSIDE this method, after {@link #findConflictsForDate}
     * runs.
     */
    private final LoadingCache<String, Bucket> scheduleOverrideDeclineBudgetBuckets;

    /**
     * Phase 561/562: the extra hours of a date. The conflict scan judges stranding against the MERGED day
     * (intended override ∪ extras) and the extras' own PUT/DELETE reuse this class's whole guarded write
     * (one lock, one cap, one budget) instead of a parallel service. A service, never the repository: a
     * cross-feature reach goes through the owning feature's service.
     */
    private final ScheduleExtraHoursService extraHoursService;

    /**
     * Read-only preview backing {@code POST /overrides/conflicts}: every {@code CONFIRMED} booking in
     * {@code [from, to]} that the intended override (constant across the whole range, mirroring how
     * the mobile client saves a multi-day span in one shape) would leave without availability.
     *
     * <p><b>In-transaction authz re-check (security audit finding 7).</b> This class's own convention
     * ({@link #applyOverrideWithConflictHandling}) re-verifies authority INSIDE the method as defense
     * in depth because the query below returns client/guest identities — this method previously
     * relied solely on the controller's {@code @authz.canManageMasterSchedule} SpEL gate, with no
     * compiler signal if a future internal caller (or a copy-pasted controller method) ever swapped
     * that gate for the read-only {@code canReadMasterSchedule} (which a {@code SALON_MASTER} passes).
     * {@link MasterScheduleService#requireScheduleManagementAuthority} closes that gap the same way
     * the write path already does.
     *
     * <p><b>Result cap (perf finding 4).</b> Capped at {@value #MAX_PREVIEW_RESULTS} conflicts with an
     * explicit {@link OverrideConflictPreviewResponse#truncated()} flag rather than a silent cutoff or
     * {@code Pageable}: this is a POST with a body-driven query shape (kind/mode/intervals/times), not
     * a plain paginated GET, so there is no natural {@code ?page=}/{@code ?size=} query-param home for
     * a {@code Pageable}; the mobile client already renders a scrollable list plus a count, so a
     * boolean it can turn into "показати ще N" messaging is strictly more useful than either a hard
     * 500 error past the cap or rows silently missing with no signal at all.
     *
     * <p><b>Scan cap (perf finding 3, 2026-07-26 re-audit) — {@code totalCount} semantics.</b>
     * {@link #loadCandidates} additionally caps the RAW row scan at {@value #MAX_CANDIDATES_SCANNED}
     * — a SEPARATE, earlier cap than {@link #MAX_PREVIEW_RESULTS} (which only trims the already-
     * filtered conflict list). When the scan itself is capped
     * ({@link OverrideConflictPreviewResponse#scanTruncated()} {@code == true}), {@code totalCount} is
     * no longer the TRUE number of conflicts in range — it is only the count of conflicts found among
     * the rows the scan managed to load, i.e. a LOWER BOUND on the true total. This can only ever
     * happen for a master with an implausibly large confirmed-booking volume across the requested
     * range (see {@value #MAX_CANDIDATES_SCANNED}'s own javadoc); {@code truncated} and
     * {@code scanTruncated} are deliberately independent signals so the caller can tell "there are
     * more conflicts than shown" apart from "the count itself may be incomplete".
     */
    @Transactional(readOnly = true)
    public OverrideConflictPreviewResponse previewConflicts(
            UUID actorId, UUID masterId, LocalDate from, LocalDate to,
            ScheduleExceptionKind kind, WeekdayMode mode,
            List<WorkIntervalDto> intervals, List<LocalTime> times) {
        return previewConflicts(actorId, masterId, from, to, kind, mode, intervals, times, false);
    }

    /**
     * Phase 587 (SCH-22): with {@code replaceExtraHours} the dates are judged against the edited hours alone
     * (the extras would be removed by the write), so no extras lookup is made.
     */
    @Transactional(readOnly = true)
    public OverrideConflictPreviewResponse previewConflicts(
            UUID actorId, UUID masterId, LocalDate from, LocalDate to,
            ScheduleExceptionKind kind, WeekdayMode mode,
            List<WorkIntervalDto> intervals, List<LocalTime> times, boolean replaceExtraHours) {
        masterScheduleService.requireScheduleManagementAuthority(actorId, masterId);
        dateMath.assertExpandable(from, to);
        WeekdayMode effectiveMode = mode != null ? mode : WeekdayMode.INTERVAL;
        AvailableDay overrideDay = ScheduleConflictCalculator.intendedOf(kind, effectiveMode, intervals, times);
        // SCH-47: a CUSTOM_HOURS write never removes extras, so each date is judged against override ∪ extras;
        // a DAY_OFF write removes them, so it is judged against the empty day (no extras lookup needed).
        Map<LocalDate, ExtraHoursDto> extrasByDate = kind == ScheduleExceptionKind.CUSTOM_HOURS && !replaceExtraHours
                ? extraHoursService.findExtrasInRange(masterId, from, to) : Map.of();

        return buildPreview(loadCandidates(masterId, from, to), candidate -> {
            LocalDate date = kyivDate(candidate.startsAt());
            return ScheduleConflictCalculator.conflicts(
                    ExtraHoursMerger.merge(overrideDay, extrasByDate.get(date)),
                    date, candidate.startsAt(), candidate.endsAt());
        });
    }

    /**
     * Read-only preview backing {@code POST /extra-hours/conflicts} (SCH-44): every {@code CONFIRMED} booking of
     * the date that replacing the date's extras with the INTENDED set (empty = remove) would leave without
     * availability — i.e. covered by the date's current merged day but not by {@code base ∪ intended}. Same
     * shape, caps and in-transaction authority re-check as {@link #previewConflicts}; writes nothing.
     */
    @Transactional(readOnly = true)
    public OverrideConflictPreviewResponse previewExtraHoursConflicts(
            UUID actorId, UUID masterId, ExtraHoursConflictQueryRequest request) {
        masterScheduleService.requireScheduleManagementAuthority(actorId, masterId);
        dateMath.assertExpandable(request.date(), request.date());
        ExtraHoursChange change = extraHoursService.planChange(masterId, request.date(), intendedExtras(
                request.effectiveMode(), request.intervals(), request.times()));
        return buildPreview(loadCandidates(masterId, request.date(), request.date()),
                strandedBy(change, request.date()));
    }

    /**
     * Read-only preview backing {@code POST /overrides/conflicts} with {@code kind = CLEAR} (phase 580, SCH-51):
     * every {@code CONFIRMED} booking in {@code [from, to]} that resetting the dates' overrides to the weekly
     * template would leave without availability (judged against template day ∪ extras). Dates without an
     * override change nothing and never conflict. Same shape, caps and authority re-check as the other previews;
     * writes nothing.
     */
    @Transactional(readOnly = true)
    public OverrideConflictPreviewResponse previewClearConflicts(
            UUID actorId, UUID masterId, LocalDate from, LocalDate to) {
        masterScheduleService.requireScheduleManagementAuthority(actorId, masterId);
        dateMath.assertExpandable(from, to);
        CandidateScan scan = loadCandidates(masterId, from, to);
        // An empty scan has nothing to judge: skip the template/override/extras statements entirely.
        Predicate<OverrideConflictCandidate> conflicting = scan.candidates().isEmpty()
                ? candidate -> false : clearConflictPredicate(masterId, from, to);
        return buildPreview(scan, conflicting);
    }

    /** The preview result for {@code scan}: the conflicting candidates, capped, with both truncation signals. */
    private OverrideConflictPreviewResponse buildPreview(
            CandidateScan scan, Predicate<OverrideConflictCandidate> conflicting) {
        List<OverrideConflictResponse> all = scan.candidates().stream()
                .filter(conflicting)
                .map(this::toResponse)
                .toList();

        boolean resultTruncated = all.size() > MAX_PREVIEW_RESULTS;
        List<OverrideConflictResponse> page = resultTruncated ? all.subList(0, MAX_PREVIEW_RESULTS) : all;
        return new OverrideConflictPreviewResponse(page, all.size(), resultTruncated, scan.scanTruncated());
    }

    /**
     * Write orchestration backing {@code PUT /overrides/{date}}: recomputes conflicts for
     * {@code request.date()} INSIDE this transaction (never trusting a client-supplied id list —
     * "consent means cancel whatever overlaps"), then either rejects the write (409, no
     * {@code cancelOverlapping} consent), writes it as-is (no conflicts — byte-for-byte the old
     * behaviour), or writes it and declines every conflict, all before this method returns.
     */
    @Transactional
    public ScheduleOverrideResponse applyOverrideWithConflictHandling(
            UUID actorId, UUID masterId, ScheduleOverrideRequest request) {
        return guardedWrite(actorId, masterId, request.date(), request.cancelOverlapping(),
                () -> findConflictsForDate(
                        masterId, request.date(), request.kind(), request.effectiveMode(),
                        request.intervals(), request.times(), request.replaceExtraHours()),
                master -> {
                    // D7 (SCH-47): a DAY_OFF write removes the date's extras in this same transaction, under
                    // the same advisory lock, after the gate above counted bookings inside them as stranded.
                    // The removal rides INSIDE upsertOverride's single search-visibility capture/flip and its
                    // single cache eviction (the hook), so the write pays for each exactly once. A CUSTOM_HOURS
                    // write, a template write and a range apply never touch extras.
                    // Phase 587: CUSTOM_HOURS + replaceExtraHours (the per-date editor save, SCH-50) takes the
                    // same hook, so the whole day is replaced atomically under the one lock.
                    Optional<ScheduleExtraHours> stored =
                            request.kind() == ScheduleExceptionKind.DAY_OFF || request.replaceExtraHours()
                                    ? extraHoursService.findStoredExtras(masterId, request.date())
                                    : Optional.empty();
                    if (stored.isPresent()) {
                        return masterScheduleService.upsertOverride(actorId, masterId, request,
                                () -> extraHoursService.deleteExtraHoursWithinOverrideWrite(stored.get()));
                    }
                    return masterScheduleService.upsertOverride(actorId, masterId, request);
                });
    }

    /**
     * Write orchestration backing {@code DELETE /overrides/{date}?cancelOverlapping=} (phase 580, SCH-51): the
     * same guarded write as the override PUT — authority, advisory lock, conflict scan, 100-cap, consent 409,
     * decline budget, decline + notify, one eviction — with the date's override removed. The intended
     * availability is the template day ∪ the date's extras (a clear never touches extras, SCH-47). A date with
     * no override strands nothing, so it stays the idempotent no-op it always was.
     */
    @Transactional
    public void applyOverrideClearWithConflictHandling(
            UUID actorId, UUID masterId, LocalDate date, boolean cancelOverlapping) {
        // A past date is a plain 400 BEFORE the guarded write: no lock, no scan, no decline budget spent.
        if (!dateMath.isEditable(date)) {
            throw new BusinessException("Cannot edit a schedule for a past date");
        }
        // Authority first (a foreign actor still gets 403, never the no-op 204), then a lock-free existence
        // check: a date with no override strands nothing, so it stays a cheap idempotent no-op.
        masterScheduleService.requireScheduleManagementAuthority(actorId, masterId);
        if (!masterScheduleService.hasOverride(masterId, date)) {
            return;
        }
        guardedWrite(actorId, masterId, date, cancelOverlapping,
                () -> loadClearConflicts(masterId, date),
                master -> {
                    masterScheduleService.clearOverride(actorId, masterId, date);
                    return null;
                });
    }

    /**
     * Write orchestration backing {@code PUT /extra-hours/{date}} (SCH-44): the same guarded write as the
     * override — authority, advisory lock, conflict scan, 100-cap, consent 409, decline budget, decline +
     * notify, one eviction — with the date's extras replaced instead of its override. Stranded = covered by the
     * current merged day but not by {@code base ∪ new extras}, so a replace that only adds never conflicts.
     */
    @Transactional
    public ExtraHoursResponse applyExtraHoursReplaceWithConflictHandling(
            UUID actorId, UUID masterId, LocalDate date, ExtraHoursRequest request) {
        // planReplace validates and resolves the day + the stored row ONCE; the write reuses that plan.
        AtomicReference<ReplacePlan> plan = new AtomicReference<>();
        return guardedWrite(actorId, masterId, date, request.cancelOverlapping(),
                () -> {
                    plan.set(extraHoursService.planReplace(
                            masterId, date, request.mode(), request.intervals(), request.times()));
                    return loadStranded(masterId, date, plan.get().change());
                },
                master -> extraHoursService.replaceExtraHours(master, actorId, date, plan.get()));
    }

    /**
     * Write orchestration backing {@code DELETE /extra-hours/{date}?cancelOverlapping=} (SCH-44): the same
     * guarded write with the date's extras removed; stranded = covered by the current merged day but not by the
     * base alone. Deleting a date with no extras strands nothing, so it is an idempotent no-op.
     */
    @Transactional
    public void applyExtraHoursDeleteWithConflictHandling(
            UUID actorId, UUID masterId, LocalDate date, boolean cancelOverlapping) {
        // A past date is a plain 400 BEFORE the guarded write: no lock, no scan, no decline budget spent.
        if (!dateMath.isEditable(date)) {
            throw new BusinessException("Cannot edit extra hours for a past date");
        }
        guardedWrite(actorId, masterId, date, cancelOverlapping,
                () -> loadStranded(masterId, date, extraHoursService.planChange(masterId, date, null)),
                master -> extraHoursService.deleteExtraHours(actorId, masterId, date));
    }

    /**
     * Write orchestration backing {@code POST /extra-hours/{date}/add}: adding never strands a booking, so there
     * is no scan, consent or budget — but {@code add} is a read-merge-write of the date's single row, so it takes
     * the same per-master advisory lock as every other extras write (authority first, lock second): two
     * concurrent adds on one date serialize instead of losing an update or colliding on the first insert.
     */
    @Transactional
    public EffectiveDayResponse addExtraHoursUnderLock(
            UUID actorId, UUID masterId, LocalDate date, AddExtraHoursRequest request) {
        masterScheduleService.requireScheduleManagementAuthority(actorId, masterId);
        acquireMasterLock(masterId);
        return extraHoursService.addExtraHours(actorId, masterId, date, request);
    }

    /**
     * Write orchestration backing {@code POST/PUT /weekly-schedules} (B581, SCH-D12): the template save deletes
     * the master's overrides in its range, so it takes the same per-master advisory lock as every override /
     * extras / booking write (authority first, lock second) — {@link MasterScheduleService} runs the lock hook
     * after its own validation and before the overlap check and the delete. The lock lives on this side because
     * this service already depends on {@link MasterScheduleService}; the reverse edge would cycle.
     */
    @Transactional
    public WeeklyScheduleResponse upsertWeeklyScheduleUnderLock(
            UUID actorId, UUID masterId, UUID scheduleId, WeeklyScheduleRequest request) {
        return masterScheduleService.upsertWeeklySchedule(
                actorId, masterId, scheduleId, request, () -> acquireMasterLock(masterId));
    }

    private void acquireMasterLock(UUID masterId) {
        if (bookingRepository.acquireAdvisoryLockWithTimeout(masterId) == null) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "Advisory lock acquisition failed");
        }
    }

    /**
     * The one guarded-write skeleton shared by the override write and the extras write — extracted verbatim
     * from the former {@code applyOverrideWithConflictHandling} body, so there is exactly one lock, one cap, one
     * consent rule, one budget and one decline path (REUSE-FIRST). {@code conflictFinder} runs AFTER the
     * authority check and the lock; {@code write} runs after consent and the budget, immediately before the
     * declines.
     */
    private <T> T guardedWrite(
            UUID actorId, UUID masterId, LocalDate date, boolean cancelOverlapping,
            Supplier<List<OverrideConflictCandidate>> conflictFinder, Function<Master, T> write) {
        // Defense in depth (mirrors upsertOverride's own internal re-check): confirm write authority
        // BEFORE the booking-conflict query below ever runs, even though the controller's SpEL gate
        // already covers this endpoint — that query returns client/guest identities.
        //
        // Perf audit finding 8 (double Master load, KEPT — judgment call, not fixed). This call
        // loads Master via MasterScheduleService#loadActiveMaster, and moments later
        // masterScheduleService.upsertOverride() loads the SAME row again internally. Only the
        // AUTHORIZATION check needs to run twice here (defense in depth); the entity load itself is
        // incidental to it. Deduplicating would mean either (a) threading a pre-loaded Master through
        // a new upsertOverride overload — but upsertOverride is a PUBLIC method with its own direct
        // callers (MasterScheduleServiceIT / MasterScheduleEdgeCaseIT / MasterScheduleSecurityIT all
        // call it directly, per its own class javadoc's "OQ-1 — REVERSED" section, exercising the
        // override CRUD invariants in isolation) that do NOT pre-authorize — a two-overload split
        // risks a future caller reaching the no-recheck overload without ever having authorized, a
        // silent authorization bypass; or (b) inlining upsertOverride's body here, duplicating
        // write logic this class's own javadoc says it must never do. Both cost more in coupling/risk
        // than the load saves: it is one indexed-PK-anchored JOIN FETCH across three tables
        // (`masterRepository.findByIdWithUserAndSalon` — master ⋈ user ⋈ salon, not a bare
        // single-row lookup) on a write path that already takes an advisory lock and issues several
        // more queries (conflict scan, override upsert, N decline writes) in the same transaction —
        // not a measurable hot-path cost relative to everything else this transaction already does.
        // Kept as-is.
        Master authorizedMaster = masterScheduleService.requireScheduleManagementAuthority(actorId, masterId);

        // Perf/consistency fix (backend-perf audit finding 2): this transaction can UPDATE many
        // `bookings` rows for masterId (every declined conflict) without ever taking the per-master
        // advisory lock the booking create/reschedule paths take (BookingRepository.acquireAdvisoryLock
        // /acquireAdvisoryLockWithTimeout, salt 0) before their own overlap check — so the two write
        // paths were not serialized against each other. Taken AFTER authorization (never before —
        // the same authz-before-lock ordering every transition method in this package already follows,
        // so a foreign/guessed masterId rejects instantly rather than after waiting on a lock it should
        // never have been allowed to attempt) and BEFORE the conflict query below, so the whole
        // "detect conflicts → decline them → write the override" sequence is serialized against a
        // concurrent create/reschedule for the SAME master exactly like the booking-write paths
        // serialize against each other. Reuses the exact fused lock+lock_timeout helper
        // GuestBookingService uses (no preceding client lock on this path) — never a hand-rolled
        // pg_advisory_xact_lock call.
        acquireMasterLock(masterId);

        List<OverrideConflictCandidate> conflicts = conflictFinder.get();

        // Abuse backstop (backend-security audit finding 5b) — see MAX_CONFLICTS_PER_WRITE's javadoc.
        // Rejected unconditionally, even with cancelOverlapping=true: this is single-date/single-master
        // by construction, so a legitimate day never approaches this ceiling.
        if (conflicts.size() > MAX_CONFLICTS_PER_WRITE) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    ("This override would decline %d bookings, exceeding the %d-per-write "
                            + "abuse-prevention limit")
                                    .formatted(conflicts.size(), MAX_CONFLICTS_PER_WRITE));
        }
        if (!conflicts.isEmpty() && !cancelOverlapping) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    ("This override would leave %d confirmed booking(s) without availability; "
                            + "resubmit with cancelOverlapping=true to confirm cancellation")
                                    .formatted(conflicts.size()));
        }

        // This write's per-request rate-limit exposure is the ordinary destructive-bulk-write concern
        // (see RateLimitConfig#scheduleOverrideWriteBuckets and BookingRateLimitFilter), enforced in the
        // filter BEFORE this method runs. Phase 474 notifies every declined visit (fixed copy, no note —
        // the guest SMS carries no provider free text), bounded by MAX_CONFLICTS_PER_WRITE and the
        // decline budget below plus the SMS gate at drain time (walk-in guests: per-phone budget charged once
        // per visit; LINK guests: OTP-verified, one message per booking — phase 478).
        //
        // 2026-07-26 re-audit, security audit finding 1 (MEDIUM) — a DIFFERENT proportional charge is
        // reintroduced below, from a bucket dedicated to THIS route (never the SMS-driven
        // bookingDeclineBuckets): the per-request (100) and per-minute (50) caps are independent, so
        // their PRODUCT is unbounded without this. All-or-nothing, BEFORE any decline executes — same
        // placement as the MAX_CONFLICTS_PER_WRITE check above — so a rejection mutates nothing.
        if (!conflicts.isEmpty()) {
            consumeDeclineBudget(actorId, conflicts.size());
        }

        T response = write.apply(authorizedMaster);
        declineConflicts(actorId, conflicts);
        // The ONLY eviction this class still owns for the write — see the class javadoc's perf note.
        if (!conflicts.isEmpty()) {
            registerMasterCalendarEviction(masterId);
            // Audit trail (security audit finding 2, LOW): the operational signal an abusive or
            // accidental mass-cancellation leaves on the server side. Ids and a count only — never a client name, phone, email, or
            // booking note/comment (Anti-Bug §I, track 25.x rules). INFO (not DEBUG) so it is actually
            // visible in production by default; the "Schedule override mass-decline:" prefix makes it
            // greppable for alerting, mirroring MasterService#rotateMasterSalon's audit-log convention.
            log.info("Schedule override mass-decline: actor={} master={} date={} declinedCount={}",
                    actorId, masterId, date, conflicts.size());
        }
        return response;
    }

    /**
     * Consumes {@code declineCount} tokens from the caller's aggregate decline budget (security audit
     * finding 1) — see {@code RateLimitConfig#scheduleOverrideDeclineBudgetCapacity}'s javadoc for the
     * capacity/window and the arithmetic behind them. Throws before any decline executes; nothing is
     * mutated on rejection.
     */
    private void consumeDeclineBudget(UUID actorId, int declineCount) {
        Bucket bucket = scheduleOverrideDeclineBudgetBuckets.get(actorId.toString());
        if (!bucket.tryConsume(declineCount)) {
            throw new ScheduleOverrideDeclineBudgetExceededException(DECLINE_BUDGET_RETRY_AFTER_SECONDS);
        }
    }

    private List<OverrideConflictCandidate> findConflictsForDate(
            UUID masterId, LocalDate date, ScheduleExceptionKind kind, WeekdayMode mode,
            List<WorkIntervalDto> intervals, List<LocalTime> times, boolean replaceExtraHours) {
        // SCH-47: judged against the intended override UNITED with the date's extras for CUSTOM_HOURS (bookings
        // inside extras are not stranded); a DAY_OFF write, or a CUSTOM_HOURS write with replaceExtraHours
        // (SCH-50), removes the extras, so extras are not looked up (no extra statement either).
        ExtraHoursDto extras = kind == ScheduleExceptionKind.CUSTOM_HOURS && !replaceExtraHours
                ? extraHoursService.findExtras(masterId, date).orElse(null) : null;
        AvailableDay intended = ExtraHoursMerger.merge(
                ScheduleConflictCalculator.intendedOf(kind, mode, intervals, times), extras);
        // scanTruncated() is intentionally ignored here — see MAX_CANDIDATES_SCANNED's javadoc: a
        // single calendar day cannot physically contain enough non-overlapping bookings for one
        // master to ever reach that cap, so this write path's candidate set is always complete.
        return loadCandidates(masterId, date, date).candidates().stream()
                .filter(candidate -> ScheduleConflictCalculator.conflicts(
                        intended, date, candidate.startsAt(), candidate.endsAt()))
                .toList();
    }

    /**
     * A booking conflicts with a CLEAR iff its date carries an override and the template day ∪ extras of that
     * date (what the date reverts to, SCH-47) does not cover it. Both lookups are one statement per range, and
     * the extras lookup is skipped when no date in range has an override.
     */
    private Predicate<OverrideConflictCandidate> clearConflictPredicate(UUID masterId, LocalDate from, LocalDate to) {
        Map<LocalDate, EffectiveDayResponse> templateDays =
                masterScheduleService.resolveTemplateDaysUnderOverrides(masterId, from, to);
        Map<LocalDate, ExtraHoursDto> extrasByDate = templateDays.isEmpty()
                ? Map.of() : extraHoursService.findExtrasInRange(masterId, from, to);
        return candidate -> {
            LocalDate date = kyivDate(candidate.startsAt());
            EffectiveDayResponse templateDay = templateDays.get(date);
            return templateDay != null && ScheduleConflictCalculator.conflicts(
                    ExtraHoursMerger.merge(ExtraHoursMerger.baseOf(templateDay), extrasByDate.get(date)),
                    date, candidate.startsAt(), candidate.endsAt());
        };
    }

    /** The date's CONFIRMED bookings a CLEAR strands; the predicate is only built when there is something to judge. */
    private List<OverrideConflictCandidate> loadClearConflicts(UUID masterId, LocalDate date) {
        List<OverrideConflictCandidate> candidates = loadCandidates(masterId, date, date).candidates();
        if (candidates.isEmpty()) {
            return List.of();
        }
        return candidates.stream().filter(clearConflictPredicate(masterId, date, date)).toList();
    }

    /** The date's CONFIRMED bookings that {@code change} strands (covered now, not covered afterwards). */
    private List<OverrideConflictCandidate> loadStranded(UUID masterId, LocalDate date, ExtraHoursChange change) {
        return loadCandidates(masterId, date, date).candidates().stream()
                .filter(strandedBy(change, date))
                .toList();
    }

    /**
     * A booking is stranded by an extras change iff the CURRENT merged day covers it and the intended one does
     * not — a booking already outside today's availability (e.g. left behind by an unguarded template shrink,
     * SCH-E05) is not this write's doing and never blocks it.
     */
    private static Predicate<OverrideConflictCandidate> strandedBy(ExtraHoursChange change, LocalDate date) {
        return candidate -> !ScheduleConflictCalculator.conflicts(
                        change.current(), date, candidate.startsAt(), candidate.endsAt())
                && ScheduleConflictCalculator.conflicts(
                        change.intended(), date, candidate.startsAt(), candidate.endsAt());
    }

    private static ExtraHoursDto intendedExtras(
            WeekdayMode mode, List<WorkIntervalDto> intervals, List<LocalTime> times) {
        return new ExtraHoursDto(mode, intervals == null ? List.of() : intervals, times == null ? List.of() : times);
    }

    /**
     * Declines every conflicting booking, routed by {@link OverrideConflictCandidate#appointmentId}
     * — never new transition logic, just dispatch onto the two existing decline paths (see the
     * class javadoc). Always passes a {@code null} note (D2 REVISED — see
     * {@link ScheduleOverrideRequest}'s class javadoc: a master taking a day-off/pause gives no
     * reason); both target methods still call {@code BookingComments.normalize} internally on that
     * {@code null}, exactly as every other decline caller relies on.
     *
     * <p><b>Grouped by appointment (perf finding 1).</b> Standalone conflicts (no appointment) are
     * declined one call each — {@link BookingService#declineBookingForBatch} only ever touches its
     * OWN single row, so that is already O(1) per booking. Appointment-child conflicts are grouped by
     * {@code appointmentId} first: every conflicting sibling of the SAME visit is declined through
     * ONE {@link AppointmentTransitionService#declineAppointmentItems} call, not one call per sibling
     * — see that method's javadoc for the O(K²)→O(K) mechanism. Both decline paths run with eviction
     * suppressed ({@code evictAfterCommit = false} / the {@code ForBatch} variant); the caller
     * ({@link #applyOverrideWithConflictHandling}) performs the single combined eviction.
     *
     * <p><b>Notifications (phase 474, SCH-37 / NTF-40 — reverses the 2026-07-26 D6).</b> After ALL
     * declines, in this same transaction, every declined booking is notified exactly like a provider
     * decline, through the existing calls: a standalone booking via
     * {@link BookingService#enqueueProviderDeclineNotifications} (the {@code PATCH /bookings/{id}/decline}
     * set), a visit ONCE via {@link AppointmentTransitionService#enqueueVisitItemsDeclineOutbox}
     * (D4 — siblings declined in one write give one notice; a guest visit gets one {@code STATUS_CHANGED} row
     * per declined item instead, phase 478 / GST-75). The note is {@code null} by construction
     * (D2). Enqueues run after every decline so the outbox INSERTs never interleave with a decline's
     * own reads; a rollback drops them together with the declines.
     *
     * <p><b>Statement cost (phase 474 audit-fix, findings 1/3/4).</b> Every outbox row is queued first
     * (no read in between), then ALL in-app {@code BOOKING_DECLINED} rows go in ONE statement
     * ({@link InAppNotificationService#notifyBookingEventsBulk}), whose auto-flush sends the queued
     * outbox rows as JDBC batches of {@code hibernate.jdbc.batch_size} (50). The notification leg is
     * therefore {@code ceil(outboxRows / 50) + 1} statements: 2 for up to 25 visits, 5 at the
     * {@value #MAX_CONFLICTS_PER_WRITE}-conflict cap (≤ 200 outbox rows) — never one per visit.
     */
    private void declineConflicts(UUID actorId, List<OverrideConflictCandidate> conflicts) {
        Map<UUID, List<OverrideConflictCandidate>> byAppointment = new LinkedHashMap<>();
        List<Booking> declinedStandalone = new ArrayList<>();
        for (OverrideConflictCandidate candidate : conflicts) {
            if (candidate.appointmentId() == null) {
                declinedStandalone.add(bookingService.declineBookingForBatch(actorId, candidate.bookingId(),
                        new StatusUpdateRequest(CancellationReason.PROVIDER_UNAVAILABLE, null)));
            } else {
                byAppointment.computeIfAbsent(candidate.appointmentId(), id -> new ArrayList<>())
                        .add(candidate);
            }
        }

        List<AppointmentTransitionService.VisitItemsDecline> declinedVisits = new ArrayList<>(byAppointment.size());
        for (Map.Entry<UUID, List<OverrideConflictCandidate>> entry : byAppointment.entrySet()) {
            List<UUID> bookingIds = entry.getValue().stream()
                    .map(OverrideConflictCandidate::bookingId)
                    .collect(Collectors.toList());
            declinedVisits.add(appointmentTransitionService.declineAppointmentItems(
                    actorId, entry.getKey(), bookingIds,
                    new AppointmentProviderNoteRequest(null), false));
        }

        notifyDeclined(actorId, declinedStandalone, declinedVisits);
    }

    /**
     * Phase 474 — one provider-decline notice per declined standalone booking and per visit (D4): every outbox
     * row first, then ONE bulk in-app write for all of them (see {@link #declineConflicts}'s statement-cost note).
     */
    private void notifyDeclined(UUID actorId, List<Booking> declinedStandalone,
                                List<AppointmentTransitionService.VisitItemsDecline> declinedVisits) {
        List<BookingEventTarget> feed = new ArrayList<>(declinedStandalone.size() + declinedVisits.size());
        for (Booking booking : declinedStandalone) {
            bookingService.enqueueProviderDeclineOutbox(booking, actorId);
            feed.add(BookingEventTarget.forBooking(booking));
        }
        for (AppointmentTransitionService.VisitItemsDecline visit : declinedVisits) {
            appointmentTransitionService.enqueueVisitItemsDeclineOutbox(visit, actorId).ifPresent(feed::add);
        }
        if (!feed.isEmpty()) {
            inAppNotificationService.notifyBookingEventsBulk(InAppNotificationType.BOOKING_DECLINED, feed, actorId);
        }
    }

    /**
     * The single combined after-commit eviction this class owns for a write that declined ≥1
     * conflict (perf finding 3). {@code masterId} is the ONLY master ever touched by one
     * {@code PUT /overrides/{date}} write (the write is single-date/single-master by construction —
     * see the design-premise correction in the 2026-07-26 audit), so there is no per-booking
     * (masterId, salonId) set to collect: it is already the method parameter. Mirrors
     * {@code MasterScheduleService#evictSlotsAfterCommit}'s single batched after-commit pattern
     * (register-once, skip entirely when no transaction is active — never a synchronous fallback
     * that would run the scan before commit, Anti-Bug §F-2) rather than the N independent
     * {@code registerSlotEviction}/{@code registerEviction} calls the two decline methods would
     * otherwise each make.
     */
    private void registerMasterCalendarEviction(UUID masterId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cachePrefixEvictor.evictByKeyPrefixNow(masterId, "master-calendar");
            }
        });
    }

    /**
     * Every {@code CONFIRMED} booking of {@code masterId} in {@code [from, to]} — ONE query for the
     * whole range (Anti-Bug §E), never one per expanded date. {@code notBefore} folds the range
     * floor and the "not already started" clock guard into a single lower bound (see
     * {@link BookingRepository#findConfirmedCandidatesForOverrideConflictCheck}'s javadoc).
     *
     * <p>Requests {@value #MAX_CANDIDATES_SCANNED} {@code + 1} rows (the classic "limit-plus-one"
     * trick, perf finding 3): if the query actually returns the extra row, the scan was truncated —
     * that sentinel row is dropped before returning, so callers never see more than
     * {@value #MAX_CANDIDATES_SCANNED} candidates regardless.
     */
    private CandidateScan loadCandidates(UUID masterId, LocalDate from, LocalDate to) {
        OffsetDateTime windowStart = from.atStartOfDay(TimeZones.KYIV).toOffsetDateTime();
        OffsetDateTime windowEnd = to.plusDays(1).atStartOfDay(TimeZones.KYIV).toOffsetDateTime();
        OffsetDateTime now = OffsetDateTime.now(clock);
        OffsetDateTime notBefore = windowStart.isAfter(now) ? windowStart : now;
        List<OverrideConflictCandidate> rows = bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(
                masterId, notBefore, windowEnd, PageRequest.of(0, MAX_CANDIDATES_SCANNED + 1));
        boolean scanTruncated = rows.size() > MAX_CANDIDATES_SCANNED;
        List<OverrideConflictCandidate> candidates = scanTruncated ? rows.subList(0, MAX_CANDIDATES_SCANNED) : rows;
        return new CandidateScan(candidates, scanTruncated);
    }

    /**
     * {@link #loadCandidates}'s result: the (possibly query-capped) candidate rows plus a signal
     * distinct from {@link OverrideConflictPreviewResponse#truncated()} — see
     * {@value #MAX_CANDIDATES_SCANNED}'s javadoc.
     */
    private record CandidateScan(List<OverrideConflictCandidate> candidates, boolean scanTruncated) {
    }

    private OverrideConflictResponse toResponse(OverrideConflictCandidate candidate) {
        return new OverrideConflictResponse(
                candidate.bookingId(),
                candidate.appointmentId(),
                kyivDate(candidate.startsAt()),
                candidate.startsAt(),
                candidate.endsAt(),
                candidate.clientDisplayName(),
                candidate.serviceName());
    }

    private static LocalDate kyivDate(OffsetDateTime instant) {
        return instant.atZoneSameInstant(TimeZones.KYIV).toLocalDate();
    }
}
