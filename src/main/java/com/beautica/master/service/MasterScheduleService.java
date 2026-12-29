package com.beautica.master.service;

import com.beautica.booking.service.BookingMasterService;
import com.beautica.common.DateRange;
import com.beautica.common.cache.MasterCachePrefixEvictor;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ScheduleErrorCode;
import com.beautica.common.exception.ScheduleValidationException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.security.AuthorizationService;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.EffectiveDaySource;
import com.beautica.master.dto.ExtraHoursDto;
import com.beautica.master.dto.MasterWorkingDayResponse;
import com.beautica.master.dto.ScheduleOverrideRequest;
import com.beautica.master.dto.ScheduleOverrideResponse;
import com.beautica.master.dto.WeeklyScheduleDayRequest;
import com.beautica.master.dto.WeeklyScheduleRequest;
import com.beautica.master.dto.WeeklyScheduleResponse;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.DiscreteTime;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.OverrideDiscreteTime;
import com.beautica.master.entity.ScheduleException;
import com.beautica.master.entity.ScheduleExceptionInterval;
import com.beautica.master.entity.ScheduleExceptionKind;
import com.beautica.master.entity.ScheduleExtraHours;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.master.entity.WeeklySchedule;
import com.beautica.master.entity.WeeklyScheduleDayWindow;
import com.beautica.master.entity.WorkingInterval;
import com.beautica.master.repository.MasterRepository;
import com.beautica.master.repository.ScheduleExceptionRepository;
import com.beautica.master.repository.ScheduleExtraHoursRepository;
import com.beautica.master.repository.WeeklyScheduleRepository;
import com.beautica.service.service.SalonCatalogCacheEvictor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

/**
 * Phase 15.4: owns the business invariants of the master schedule model (weekly templates with a
 * validity window, per-date overrides) and the canonical effective-availability resolver.
 *
 * <p><b>Ownership / IDOR.</b> Every public method resolves the target {@link Master} and calls
 * {@link AuthorizationService#enforceCanManageMasterSchedule} (writes) before touching the schedule —
 * the repository finders are intentionally unscoped, so this service is the only gate. A master can
 * never read or write another master's schedule.
 *
 * <p><b>OQ-1 — REVERSED (2026-07-26 design, "schedule override over existing bookings").</b> This
 * class itself still has no {@code BookingRepository} dependency and {@link #upsertOverride} still
 * performs an unconditional write when called directly — it remains the low-level "just persist
 * this override" primitive, and stays booking-agnostic on purpose (no cross-feature repository
 * coupling in this class; see {@code AuthorizationService}/{@code hasManagementAccess} for the only
 * kind of cross-feature reach this service makes). The former "always allowed, never blocked by nor
 * mutating existing bookings" guarantee is what changed: {@code POST /overrides/{date}} is no
 * longer wired to call this method directly. It is wired to
 * {@code com.beautica.booking.service.ScheduleOverrideConflictService#applyOverrideWithConflictHandling},
 * which recomputes conflicting {@code CONFIRMED} bookings inside the SAME write transaction, either
 * rejects the write with a 409 (no {@code cancelOverlapping} consent) or declines every conflict
 * (via the existing single-booking/appointment-child decline paths) immediately after calling this
 * method. Any OTHER future caller of {@link #upsertOverride} — bypassing that orchestrator — reverts
 * to the old unconditional-write behaviour; there is intentionally no enforcement inside this class
 * that prevents that, exactly as there was none enforcing OQ-1 before. <b>OQ-3 (gaps).</b> An
 * uncovered date resolves to {@link EffectiveDaySource#NO_SCHEDULE} with empty intervals.
 *
 * <p><b>No N+1.</b> {@link #resolveEffectiveRange} bulk-loads overrides and overlapping templates for the
 * whole window in two queries, then folds each date in-memory via {@link DateRange}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MasterScheduleService {

    private static final int MAX_INTERVALS_PER_DAY = 6;
    private static final int MAX_DISCRETE_TIMES_PER_DAY = 24;

    /**
     * Every master-availability cache a SCHEDULE write can invalidate. All five are keyed by a SpEL inline
     * list whose first element is the masterId, so all five are evicted by the same master-prefix scan
     * ({@link MasterCachePrefixEvictor}):
     * <ul>
     *   <li>{@code available-slots} — {@code {masterId, date, masterServiceId}}</li>
     *   <li>{@code master-working-days} — {@code {masterId, from, to}} (schedule-shape mode)</li>
     *   <li>{@code master-usable-schedule} — {@code {masterId, from, to}} ({@link #hasUsableSchedule})</li>
     *   <li>{@code master-service-bookable} — {@code {masterId, masterServiceId, from, to}}</li>
     *   <li>{@code master-bookable-days} — {@code {masterId, from, to, masterServiceId}} (single-service)
     *       or {@code {masterId, from, to, List<UUID>}} (multi-service visit, phase 387) — the
     *       availability-aware mode of the working-days endpoint AND the public
     *       {@code GET /book/{slug}/bookable-days} calendar day-gate; masterId is first in both variants</li>
     * </ul>
     * A schedule change can flip the verdict of ANY of them for ANY of the master's services, so the write
     * path evicts the whole set; the window/date portion of those keys cannot be evicted selectively.
     */
    private static final String[] SCHEDULE_WRITE_CACHES = {
            "available-slots",
            "master-working-days",
            "master-usable-schedule",
            "master-service-bookable",
            "master-bookable-days",
            // Strict per-master verdict behind the public services tab — keyed [masterId], so the
            // same by-master sweep evicts it.
            BookingMasterService.BOOKABLE_ASSIGNMENTS_CACHE,
            // The same verdict for a period of days, keyed [masterId, from, to].
            BookingMasterService.BOOKABLE_ASSIGNMENTS_WINDOW_CACHE,
    };

    private final WeeklyScheduleRepository weeklyScheduleRepository;
    private final ScheduleExceptionRepository scheduleExceptionRepository;
    private final MasterRepository masterRepository;
    private final ScheduleDateMath dateMath;
    private final AuthorizationService authz;
    private final ScheduleMapper scheduleMapper;
    private final MasterCachePrefixEvictor cacheEvictor;
    // Phase 380 D6: the public master booking page carries `bookable`, which schedule writes flip.
    private final com.beautica.common.cache.MasterProfileCacheEvictor masterProfileCacheEvictor;
    private final SalonCatalogCacheEvictor salonCatalogCacheEvictor;
    private final MasterSearchVisibilityGuard searchVisibilityGuard;
    // Phase 562: «додаткові години» — merged into every resolved day (SCH-46); read-only here, written by
    // ScheduleExtraHoursService.
    private final ScheduleExtraHoursRepository extraHoursRepository;

    // ---- Step 2: weekly-template upsert -------------------------------------------------

    /**
     * Creates ({@code scheduleId == null}) or replaces ({@code scheduleId != null}) a master's weekly
     * template with a validity window, atomically replacing its intervals. Rejects past {@code validFrom},
     * far-future {@code validTo}, intra-day interval overlap, and window overlap with the master's other
     * schedules.
     */
    @Transactional
    public WeeklyScheduleResponse upsertWeeklySchedule(
            UUID actorId, UUID masterId, UUID scheduleId, WeeklyScheduleRequest request) {
        return upsertWeeklySchedule(actorId, masterId, scheduleId, request, () -> { });
    }

    /**
     * {@link #upsertWeeklySchedule(UUID, UUID, UUID, WeeklyScheduleRequest)} plus a hook run AFTER authorization
     * and request validation and BEFORE the window-overlap check and the override delete. The production caller
     * ({@code ScheduleOverrideConflictService#upsertWeeklyScheduleUnderLock}) passes the per-master advisory lock
     * acquisition, so a template save serialises against a concurrent override PUT / booking write (B581) while
     * this class keeps no {@code BookingRepository} dependency (the booking package already depends on this
     * service, so the lock must be supplied from that side, never injected here — no cycle). A direct caller with
     * the no-hook overload takes no lock, exactly like {@link #upsertOverride}.
     */
    @Transactional
    public WeeklyScheduleResponse upsertWeeklySchedule(
            UUID actorId, UUID masterId, UUID scheduleId, WeeklyScheduleRequest request,
            Runnable acquireMasterLock) {

        Master master = loadActiveMaster(masterId);
        authz.enforceCanManageMasterSchedule(actorId, master);

        LocalDate validFrom = request.validFrom();
        LocalDate effectiveTo = request.validTo() != null ? request.validTo() : dateMath.cap();
        dateMath.assertWithinBoundsCoded(validFrom, effectiveTo);

        List<WeeklyScheduleDayRequest> days = request.days() != null ? request.days() : List.of();
        days.forEach(this::validateWeeklyDay);
        acquireMasterLock.run();
        assertNoWindowOverlap(masterId, scheduleId, new DateRange(validFrom, request.validTo()));

        MasterSearchVisibilityGuard.Snapshot searchBefore = searchVisibilityGuard.capture(List.of(masterId));
        WeeklySchedule schedule = resolveScheduleForUpsert(scheduleId, master);
        // Snapshot BEFORE replaceDayCollections clears the collections (SCH-D12 option (f)).
        TemplateCoverage before = scheduleId == null ? TemplateCoverage.NONE : TemplateCoverage.of(schedule);
        schedule.setValidFrom(validFrom);
        schedule.setValidTo(request.validTo());
        replaceDayCollections(schedule, days);

        WeeklySchedule saved = weeklyScheduleRepository.save(schedule);
        TemplateCoverage after = TemplateCoverage.of(saved);
        // Map BEFORE the bulk delete: it clears the persistence context.
        WeeklyScheduleResponse response = scheduleMapper.toWeeklyScheduleResponse(saved);
        replaceOverridesWhereTemplateChanged(actorId, masterId, before, after);
        searchVisibilityGuard.clearSearchCachesIfFlipped(searchBefore);
        evictSlotsAfterCommit(master);
        return response;
    }

    /**
     * Phase 581 rev. 2 (SCH-D12 option (f)): deletes, in this transaction, the overrides that exist now, are dated
     * {@code [max(validFrom, today), validTo ?: cap]} and sit on a date whose weekday changed or that newly entered
     * the range. Everything else (unchanged weekdays, dates leaving a shrunk range, past dates) is kept. Extras and
     * bookings are never touched (SCH-47, BOOK-E12).
     */
    private void replaceOverridesWhereTemplateChanged(
            UUID actorId, UUID masterId, TemplateCoverage before, TemplateCoverage after) {
        LocalDate today = dateMath.today();
        LocalDate from = after.validFrom().isBefore(today) ? today : after.validFrom();
        LocalDate to = after.validTo() != null ? after.validTo() : dateMath.cap();
        if (from.isAfter(to)) {
            return;
        }
        List<LocalDate> candidates = scheduleExceptionRepository.findDatesByMasterIdAndDateBetween(masterId, from, to);
        List<LocalDate> dates = candidates.stream().filter(d -> after.changedFor(before, d)).toList();
        if (dates.isEmpty()) {
            log.info("Template save replaced overrides: actor={} master={} from={} to={} candidates={} deleted=0",
                    actorId, masterId, from, to, candidates.size());
            return;
        }
        // One bulk DELETE (children go via ON DELETE CASCADE, V71/V85); it clears the persistence context.
        int deleted = scheduleExceptionRepository.deleteByMasterIdAndDateIn(masterId, dates);
        log.info("Template save replaced overrides: actor={} master={} from={} to={} candidates={} deleted={}",
                actorId, masterId, from, to, candidates.size(), deleted);
    }

    // ---- Step 3: per-date override upsert -----------------------------------------------

    /**
     * Upserts a single per-date override (DAY_OFF or CUSTOM_HOURS): loads/authorizes the master,
     * rejects a past date, validates kind/mode consistency, then atomically replaces the override's
     * intervals. Always writes unconditionally — it does not itself query, cancel, or notify
     * {@code CONFIRMED} bookings that the new intended availability no longer covers.
     *
     * <p><b>Former OQ-1 ("always allowed") is reversed at the endpoint level, not in this method
     * body.</b> See the class-level javadoc's "OQ-1 — REVERSED" section:
     * {@code ScheduleOverrideConflictService#applyOverrideWithConflictHandling} is the only
     * production caller (via {@code MasterController}'s {@code PUT /overrides/{date}}), and it is
     * the one that recomputes booking conflicts and either rejects the write (409, no consent) or
     * declines the conflicting bookings right after this method returns, inside the same
     * transaction. Calling this method directly — as the existing {@code MasterScheduleServiceIT} /
     * {@code MasterScheduleEdgeCaseIT} / {@code MasterScheduleSecurityIT} suites still do — retains
     * the original unconditional-write behaviour with zero conflict handling, by design (those
     * suites exercise the override CRUD invariants in isolation from the booking-conflict feature).
     */
    @Transactional
    public ScheduleOverrideResponse upsertOverride(
            UUID actorId, UUID masterId, ScheduleOverrideRequest request) {
        return upsertOverride(actorId, masterId, request, () -> { });
    }

    /**
     * {@link #upsertOverride(UUID, UUID, ScheduleOverrideRequest)} plus a hook run right after the override is
     * saved and BEFORE the single search-visibility recheck and slot-cache eviction — the one place a caller
     * can fold a second mutation of the same date into this write's one capture/flip pair and one eviction
     * (B561 D7: a DAY_OFF write also removes the date's extra hours). The hook must not authorize, capture or
     * evict on its own.
     */
    @Transactional
    public ScheduleOverrideResponse upsertOverride(
            UUID actorId, UUID masterId, ScheduleOverrideRequest request, Runnable afterOverrideSaved) {

        Master master = loadActiveMaster(masterId);
        authz.enforceCanManageMasterSchedule(actorId, master);
        assertEditable(request.date());
        validateOverrideConsistency(request);

        MasterSearchVisibilityGuard.Snapshot searchBefore = searchVisibilityGuard.capture(List.of(masterId));
        ScheduleException override = scheduleExceptionRepository
                .findByMasterIdAndDateWithIntervals(masterId, request.date())
                .orElseGet(() -> ScheduleException.builder().master(master).date(request.date()).build());

        override.setKind(request.kind());
        // Phase 15.9: route a CUSTOM_HOURS override by its mode. Every upsert is a full replace, so both
        // child collections are cleared first; an INTERVAL override contributes no discrete times and an
        // EXPLICIT_TIMES override contributes no intervals. A DAY_OFF clears both.
        boolean explicitTimes = request.kind() == ScheduleExceptionKind.CUSTOM_HOURS
                && request.effectiveMode() == WeekdayMode.EXPLICIT_TIMES;
        List<WorkIntervalDto> overrideIntervals =
                request.kind() == ScheduleExceptionKind.CUSTOM_HOURS && !explicitTimes
                        ? request.intervals() : List.of();
        // Phase 15.12: display-only working window. resolveWindow yields null for a DAY_OFF and for an
        // EXPLICIT_TIMES override (both pass an empty interval list here), so a mode/kind flip clears the
        // stored bounds exactly as it clears the opposite child collection.
        //
        // ORDER MATTERS: this must run BEFORE replaceOverrideIntervals/replaceOverrideDiscreteTimes.
        // Both of those flush() mid-method (to force orphan DELETEs ahead of the re-INSERTs), and that
        // flush writes the parent row too. Setting kind=DAY_OFF above while window_start/window_end still
        // hold a previous CUSTOM_HOURS row's values would make the flushed row violate
        // chk_exc_window_kind ("a window only exists on CUSTOM_HOURS") and fail the whole upsert. Clearing
        // the window first keeps every intermediate flush state a legal row.
        WindowBounds window = resolveWindow(request.windowStart(), request.windowEnd(), overrideIntervals);
        override.setWindowStart(window != null ? window.start() : null);
        override.setWindowEnd(window != null ? window.end() : null);

        replaceOverrideIntervals(override, overrideIntervals);
        replaceOverrideDiscreteTimes(override, explicitTimes ? request.times() : List.of());

        ScheduleException saved = scheduleExceptionRepository.save(override);
        afterOverrideSaved.run();
        searchVisibilityGuard.clearSearchCachesIfFlipped(searchBefore);
        evictSlotsAfterCommit(master);
        return scheduleMapper.toOverrideResponse(saved);
    }

    /**
     * Loads the target master and verifies WRITE (schedule-management) authority — the exact
     * {@link #loadActiveMaster} + {@link AuthorizationService#enforceCanManageMasterSchedule} pair
     * {@link #upsertOverride} performs internally moments later. Exposed for
     * {@code com.beautica.booking.service.ScheduleOverrideConflictService}, which must confirm the
     * caller may manage {@code masterId}'s schedule BEFORE it runs its own booking-conflict query —
     * a query that returns client/guest identities and must not be reachable by an unauthorized
     * caller even though {@code MasterController}'s {@code @PreAuthorize} SpEL already gates the
     * same endpoint (defense in depth, matching this class's own re-check pattern on every write).
     *
     * <p>Deliberately public rather than duplicating {@code MasterRepository} + this exact
     * authorization call inside the booking package: cross-feature reach goes through a service's
     * public interface, never a sibling feature's repository directly (this class already owns the
     * "load + enforce" invariant for schedule writes; a second, drifting copy of it elsewhere would
     * be the actual anti-pattern).
     */
    public Master requireScheduleManagementAuthority(UUID actorId, UUID masterId) {
        Master master = loadActiveMaster(masterId);
        authz.enforceCanManageMasterSchedule(actorId, master);
        return master;
    }

    // ---- Step 2b: weekly-template delete ------------------------------------------------

    /**
     * Deletes a master's weekly template by id. The schedule must belong to {@code masterId}
     * (cross-master deletes surface as 404 to avoid an existence oracle). orphanRemoval cascades
     * the working_intervals. Slots are evicted after commit.
     */
    @Transactional
    public void deleteWeeklySchedule(UUID actorId, UUID masterId, UUID scheduleId) {
        Master master = loadActiveMaster(masterId);
        authz.enforceCanManageMasterSchedule(actorId, master);

        WeeklySchedule schedule = weeklyScheduleRepository.findByIdWithIntervals(scheduleId)
                .orElseThrow(() -> new NotFoundException("Schedule not found"));
        if (!schedule.getMaster().getId().equals(master.getId())) {
            // Cross-master delete attempt — surface as not-found to avoid an existence oracle.
            throw new NotFoundException("Schedule not found");
        }
        MasterSearchVisibilityGuard.Snapshot searchBefore = searchVisibilityGuard.capture(List.of(masterId));
        weeklyScheduleRepository.delete(schedule);
        searchVisibilityGuard.clearSearchCachesIfFlipped(searchBefore);
        evictSlotsAfterCommit(master);
    }

    // ---- Step 1/2 reads: list weekly templates & overrides ------------------------------

    /**
     * Lists a master's weekly templates (ordered by {@code validFrom}) with intervals projected.
     * Read authorization is enforced by the controller's {@code @authz.canReadMasterSchedule}
     * SpEL gate (Phase 15.5 / OQ-2), which performs the single ownership DB lookup; this method
     * only loads and maps. Bounded by the fixed per-master set of validity windows.
     */
    @Transactional(readOnly = true)
    public List<WeeklyScheduleResponse> listWeeklySchedules(UUID masterId) {
        return weeklyScheduleRepository.findByMasterIdOrderByValidFromAscWithIntervals(masterId).stream()
                .map(scheduleMapper::toWeeklyScheduleResponse)
                .toList();
    }

    /**
     * Lists a master's per-date overrides within {@code [from, to]} inclusive (≤366d window enforced
     * here so the controller cannot request an unbounded scan). Read authorization is enforced by the
     * controller's {@code @authz.canReadMasterSchedule} SpEL gate.
     */
    @Transactional(readOnly = true)
    public List<ScheduleOverrideResponse> listOverrides(UUID masterId, LocalDate from, LocalDate to) {
        dateMath.assertExpandable(from, to);
        return scheduleExceptionRepository
                .findByMasterIdAndDateBetweenWithIntervals(masterId, from, to).stream()
                .sorted(Comparator.comparing(ScheduleException::getDate))
                .map(scheduleMapper::toOverrideResponse)
                .toList();
    }

    // ---- Step 4: clear override ---------------------------------------------------------

    /** Deletes the override for {@code (master, date)} if present; the date reverts to template/gap. */
    @Transactional
    public void clearOverride(UUID actorId, UUID masterId, LocalDate date) {
        Master master = loadActiveMaster(masterId);
        authz.enforceCanManageMasterSchedule(actorId, master);
        assertEditable(date);

        MasterSearchVisibilityGuard.Snapshot searchBefore = searchVisibilityGuard.capture(List.of(masterId));
        scheduleExceptionRepository.findByMasterIdAndDate(masterId, date)
                .ifPresent(scheduleExceptionRepository::delete);
        searchVisibilityGuard.clearSearchCachesIfFlipped(searchBefore);
        evictSlotsAfterCommit(master);
    }

    /** Whether {@code (master, date)} currently carries an override; one indexed existence statement. */
    @Transactional(readOnly = true)
    public boolean hasOverride(UUID masterId, LocalDate date) {
        return scheduleExceptionRepository.existsByMasterIdAndDate(masterId, date);
    }

    /**
     * Phase 580 (SCH-51): the TEMPLATE day (no override, no extras) of every date in {@code [from, to]} that
     * currently carries an override — exactly the day each of those dates reverts to when its override is
     * cleared. Dates without an override are absent (clearing them is a no-op that changes nothing). Two
     * statements for the whole range (§E), never one per date.
     */
    @Transactional(readOnly = true)
    public Map<LocalDate, EffectiveDayResponse> resolveTemplateDaysUnderOverrides(
            UUID masterId, LocalDate from, LocalDate to) {
        List<LocalDate> overridden = scheduleExceptionRepository
                .findByMasterIdAndDateBetweenWithIntervals(masterId, from, to).stream()
                .map(ScheduleException::getDate)
                .toList();
        if (overridden.isEmpty()) {
            return Map.of();
        }
        List<ScheduleTemplate> windows = weeklyScheduleRepository
                .findOverlappingRangeWithIntervals(masterId, from, to).stream()
                .map(this::entityTemplate)
                .toList();
        Map<LocalDate, EffectiveDayResponse> days = new LinkedHashMap<>();
        for (LocalDate date : overridden) {
            days.put(date, resolveFromTemplate(date, firstCovering(windows, date)));
        }
        return days;
    }

    // ---- Step 5: single-date resolver ---------------------------------------------------

    /**
     * Canonical effective-availability rule for one date (Kyiv civil time). Pure: no booking subtraction,
     * no clock dependency beyond the caller. Override beats template beats gap.
     */
    @Transactional(readOnly = true)
    public EffectiveDayResponse resolveEffectiveDay(UUID masterId, LocalDate date) {
        EffectiveDayResponse base = resolveBaseDay(masterId, date);
        // Phase 562: base ∪ extras — the base fields stay the base, the merged view rides beside them.
        ExtraHoursDto extra = extraHoursRepository.findByMasterIdAndDate(masterId, date)
                .map(scheduleMapper::toExtraHoursDto).orElse(null);
        return ExtraHoursMerger.apply(base, extra);
    }

    /**
     * The date's BASE alone (override, else template, else none) — no extra-hours lookup. For a caller that
     * already holds the date's extras row (ScheduleExtraHoursService) and would otherwise pay for it twice.
     */
    @Transactional(readOnly = true)
    public EffectiveDayResponse resolveBaseDay(UUID masterId, LocalDate date) {
        var override = scheduleExceptionRepository.findByMasterIdAndDateWithIntervals(masterId, date);
        if (override.isPresent()) {
            return resolveFromOverride(date, override.get());
        }
        List<WeeklySchedule> covering =
                weeklyScheduleRepository.findOverlappingRangeWithIntervals(masterId, date, date);
        return resolveFromTemplate(date, covering.isEmpty() ? null : entityTemplate(covering.get(0)));
    }

    // ---- Step 6: range resolver (O(1) queries, in-memory fold) --------------------------

    /**
     * Effective availability for every date in {@code [from, to]} inclusive. Bulk-loads overrides and
     * overlapping templates in two queries, then folds each date in-memory — no per-date query (§E).
     *
     * <p><b>Phase 15.12 — window-free.</b> Does not project the display-only working window, and therefore
     * never initializes the LAZY {@code dayWindows} collection. This is the variant every consumer that
     * reduces the projection to availability should call: {@code SlotCalculationService} (three call
     * sites) and {@link #getClientWorkingDays}. The one consumer that renders the window —
     * {@code MasterController}'s {@code GET /effective-schedule} — calls
     * {@link #resolveEffectiveRangeForDisplay} instead.
     */
    @Transactional(readOnly = true)
    public List<EffectiveDayResponse> resolveEffectiveRange(UUID masterId, LocalDate from, LocalDate to) {
        return foldRange(masterId, from, to, ScheduleDateMath.MAX_EXPANSION_SPAN_DAYS).stream().map(ResolvedDay::day).toList();
    }

    /**
     * {@link #resolveEffectiveRange(UUID, LocalDate, LocalDate)} for the booking-horizon walk
     * ({@code SlotCalculationService#hasBookableFutureSlot}): the span ceiling is the caller's, because the horizon
     * ({@code app.booking.max-days-ahead}, 730 by default) exceeds the 366-day calendar-read cap. Same guards otherwise.
     */
    @Transactional(readOnly = true)
    public List<EffectiveDayResponse> resolveEffectiveRange(
            UUID masterId, LocalDate from, LocalDate to, long maxSpanDays) {
        return foldRange(masterId, from, to, maxSpanDays).stream().map(ResolvedDay::day).toList();
    }

    /**
     * Phase 15.12: {@link #resolveEffectiveRange} plus the display-only working-window projection, for the
     * {@code GET /effective-schedule} endpoint the mobile day editor hydrates from (it derives breaks as
     * {@code window MINUS intervals}, which is the only way an edge-flush break survives a reload).
     *
     * <p><b>Not a second resolver.</b> It runs the very same {@link #foldRange} core and then maps each
     * result through {@link #withWindow}, a purely additive step that fills two nullable fields on an
     * already-decided day. Availability is settled before decoration begins, so the window provably cannot
     * change {@link EffectiveDayResponse#isWorkingDay()} or any interval — there is one fold, one
     * precedence rule, one verdict. Only this method pays the extra batched {@code dayWindows} load.
     */
    @Transactional(readOnly = true)
    public List<EffectiveDayResponse> resolveEffectiveRangeForDisplay(
            UUID masterId, LocalDate from, LocalDate to) {
        return foldRange(masterId, from, to, ScheduleDateMath.MAX_EXPANSION_SPAN_DAYS).stream().map(this::withWindow).toList();
    }

    /**
     * The single range-fold core: bulk-loads overrides and overlapping templates in two queries, then
     * resolves every date in-memory. Returns each resolved day alongside the entity that produced it, so a
     * caller that wants the display-only window can decorate without re-querying, and a caller that does
     * not simply drops the entity — the difference is a {@code map}, never a second fold.
     *
     * <p><b>Phase 315 (D2).</b> The single-master case of {@link #loadRowsForMasters} — the loading half
     * of this method now runs through the SAME batched loader {@link #resolveEffectiveRangeBatch} uses,
     * called with a singleton {@code masterIds}. The {@code IN (:masterIds)} predicate with one element
     * is planner-equivalent to the old {@code = :masterId} form, so this method's four existing
     * consumers ({@link #resolveEffectiveRange}, {@link #resolveEffectiveRangeForDisplay} and their
     * downstream callers) see no change in result or verdict — only the SQL text differs. The FOLDING
     * half below ({@link #foldDates}) is untouched — one fold, one precedence rule, shared by both the
     * single-master and batched paths.
     */
    private List<ResolvedDay> foldRange(UUID masterId, LocalDate from, LocalDate to, long maxSpanDays) {
        // Read path: past dates are included (the calendar paints greyed history — Phase 15.5 Step 3),
        // so use the read-window guard rather than assertWithinBounds (which forbids a past start).
        dateMath.assertExpandable(from, to, maxSpanDays);
        List<LocalDate> dates = dateMath.expandInclusive(from, to, maxSpanDays);
        BatchLoadedRows rows = loadRowsForMasters(List.of(masterId), from, to, false);
        return foldDates(dates,
                rows.overridesByMaster().getOrDefault(masterId, Map.of()),
                rows.windowsByMaster().getOrDefault(masterId, List.of()),
                rows.extrasByMaster().getOrDefault(masterId, Map.of()));
    }

    /**
     * Batched, FULLY MATERIALISED counterpart of {@link #resolveEffectiveRange} — Phase 315 (D2),
     * written to kill the salon catalogue's per-master N+1. Resolves EVERY master in
     * {@code masterIds} over the SAME {@code [from, to]} window in exactly two statements total
     * (D1's {@code IN (:masterIds)} idiom, mirroring
     * {@code MasterServiceRepository#findDistinctOfferedCategoriesByMasterIds}), then folds each
     * master's rows in-memory via the exact same {@link #foldDate} core {@link #foldRange} uses —
     * no second fold, no new precedence rule.
     *
     * <p><b>Not the production gate's entry point any more (2026-09-15 perf MEDIUM-3).</b>
     * {@code SlotCalculationService#filterBookableAssignmentsBatch} now calls
     * {@link #reduceEffectiveRangeBatch} directly so it can stop at the first bookable day. This
     * eager projection remains the resolver's pinned public contract — it is what
     * {@code MasterScheduleServiceIT} and {@code SalonCatalogueBatchLoadIT} assert the fold's
     * override/template/gap precedence against, off an already-closed transaction — and it is the
     * only form safe to hand to a caller that will read the days later (see below).
     *
     * <p><b>D3 — every requested master gets an entry; absent ≠ empty.</b> The loop below iterates
     * {@code masterIds} (the caller's requested set), not the KEYS of whatever the batched queries
     * happened to return — {@code Collectors.groupingBy} would silently drop a master with zero
     * override/template rows. A master with NO schedule at all therefore still receives a full
     * {@code dates.size()}-entry list of {@link EffectiveDaySource#NO_SCHEDULE} days, exactly as
     * {@link #foldRange} would produce for that master called alone — never an empty list, which
     * {@code SlotCalculationService#hasFreeFutureSlot} cannot distinguish from an all-{@code
     * NO_SCHEDULE} list (a coincidence that would hide this bug behind the catalogue; see
     * {@code MasterScheduleServiceIT}, which pins this directly on the returned map).
     *
     * <p>Returns {@link Map#of()} for an empty {@code masterIds} without issuing any statement.
     *
     * <p><b>Fully materialised, and deliberately so.</b> Every returned day is folded before this
     * method returns, so the lists are safe to touch after the transaction closes
     * ({@code open-in-view: false}; a day's fold reads {@code WeeklySchedule#getDiscreteTimes()},
     * which the batched finder does NOT {@code JOIN FETCH}). A caller that only needs to know
     * whether SOME day satisfies a predicate must use {@link #reduceEffectiveRangeBatch} instead —
     * it folds lazily and therefore stops at the day the predicate accepts.
     */
    @Transactional(readOnly = true)
    public Map<UUID, List<EffectiveDayResponse>> resolveEffectiveRangeBatch(
            Collection<UUID> masterIds, LocalDate from, LocalDate to) {
        // List.copyOf forces the lazy view below, element by element, INSIDE this transaction —
        // that is exactly the pre-existing eager behaviour, expressed once instead of twice.
        return reduceEffectiveRangeBatch(masterIds, from, to, (masterId, days) -> List.copyOf(days));
    }

    /**
     * <b>Short-circuiting counterpart of {@link #resolveEffectiveRangeBatch}</b> (2026-09-15 perf
     * MEDIUM-3 / security MEDIUM): loads every master's schedule rows in the SAME two statements,
     * then hands {@code reducer} a per-master day list that folds <b>on first access, one day at a
     * time</b>. A reducer that stops early — {@code SlotCalculationService}'s free-slot gate returns
     * at the first bookable day — therefore materialises only the {@link EffectiveDayResponse}s it
     * actually looked at, instead of all the whole booking horizon ({@code app.booking.max-days-ahead} + 1 dates, 731 by default) per master.
     *
     * <p><b>Why this exists.</b> The gate answers a BOOLEAN, but until this method it had to be
     * handed a fully materialised whole-horizon projection per master first. The salon catalogue
     * ({@code GET /salons/{salonId}/services}) and the wish list's SALON arm
     * ({@code ServiceCatalogService#hullsForSalonServices}) both run that gate over every candidate
     * master; a wish-list page spanning 100 salons could reach ~2 000 masters and thus ~360 000 day
     * objects for a page of booleans. A typical bookable master resolves on the first or second day
     * walked, so the folded-day count collapses by two orders of magnitude.
     *
     * <p><b>The verdict is unchanged, by construction.</b> Laziness is a MATERIALISATION strategy,
     * not a rule: index {@code i} of the view is the value {@link #foldDate} produces for
     * {@code dates.get(i)} — the exact method {@link #foldDates} calls for the eager path — off the
     * exact same loaded rows, memoised so a second walk (the gate evaluates one duration per
     * distinct effective duration per master) never re-folds a day. Nothing branches on how many
     * days have been folded, so a reducer that reads every element sees the eager list verbatim;
     * {@link #resolveEffectiveRangeBatch} above IS that reducer.
     *
     * <p><b>The view must not escape {@code reducer} — and the view itself enforces that</b>
     * (2026-09-15 perf LOW). Folding touches lazily batch-fetched collections
     * ({@code discreteTimes}), so it is only legal inside this method's transaction. Control is
     * inverted for precisely that reason: the view is a lambda parameter, consumed and discarded
     * before the transaction closes. A reducer that stores the list for later use breaks that
     * contract — return the folded values ({@code List.copyOf}) instead.
     *
     * <p>The rule used to be javadoc-only, and its failure mode was the worst kind: a reducer that
     * returned {@code days} itself handed back a list whose ALREADY-FOLDED prefix reads fine and
     * whose unfolded tail dereferences detached proxies once the transaction closes
     * ({@code open-in-view: false}) — a {@code LazyInitializationException} at an arbitrary,
     * data-dependent index, far from the reducer that caused it. So the loop below marks each view
     * <b>spent</b> the moment its reducer returns, and {@code get(int)} throws
     * {@link IllegalStateException} thereafter: the contract now breaks loudly, at the first read,
     * pointing at the rule it broke. {@code size()} is deliberately still legal — it folds nothing.
     * The flag flips AFTER the reducer returns, never during, so
     * {@link #resolveEffectiveRangeBatch}'s {@code List.copyOf(days)} — which forces the whole view
     * from inside the reducer — is unaffected.
     *
     * <p><b>D3 — every requested master gets an entry; absent ≠ empty.</b> Unchanged: the loop
     * iterates {@code masterIds}, so a master with NO schedule rows still receives a full
     * {@code dates.size()}-entry view of {@link EffectiveDaySource#NO_SCHEDULE} days.
     *
     * <p>Returns {@link Map#of()} for an empty {@code masterIds} without issuing any statement.
     *
     * <p><b>No {@code IN}-list chunking (D11).</b> Postgres' bind-parameter ceiling is 65535 and the
     * {@code IN (:masterIds)} list carries one bind per master. The widest caller is no longer one
     * salon: {@code ServiceCatalogService#hullsForSalonServices} (the wish list's SALON arm) sums
     * the candidate masters of every salon on a page, capped at
     * {@code spring.data.web.pageable.max-page-size} = 100 saved rows, so the worst realistic list
     * is ~100 salons × the masters each staffs — low thousands, still more than an order of
     * magnitude below the ceiling, and the catalogue's single-salon list is far below that again.
     * The {@code LEFT JOIN FETCH intervals} cartesian on each batched query stays bounded by
     * {@code Σ(schedules × intervals)} across the requested masters. Chunking becomes necessary only
     * if a single call ever has to span tens of thousands of masters, which no current route can
     * produce.
     */
    @Transactional(readOnly = true)
    public <T> Map<UUID, T> reduceEffectiveRangeBatch(
            Collection<UUID> masterIds, LocalDate from, LocalDate to,
            BiFunction<UUID, List<EffectiveDayResponse>, T> reducer) {
        return reduceEffectiveRangeBatch(masterIds, from, to, ScheduleDateMath.MAX_EXPANSION_SPAN_DAYS, reducer);
    }

    /**
     * {@link #reduceEffectiveRangeBatch(Collection, LocalDate, LocalDate, BiFunction)} with a caller-chosen span
     * ceiling — the batched salon gate walks the whole booking horizon ({@code app.booking.max-days-ahead}, 730 by
     * default), wider than the 366-day calendar-read cap. The view still folds lazily, so a wider window costs
     * only the dates the reducer actually reads.
     */
    @Transactional(readOnly = true)
    public <T> Map<UUID, T> reduceEffectiveRangeBatch(
            Collection<UUID> masterIds, LocalDate from, LocalDate to, long maxSpanDays,
            BiFunction<UUID, List<EffectiveDayResponse>, T> reducer) {
        if (masterIds.isEmpty()) {
            return Map.of();
        }
        dateMath.assertExpandable(from, to, maxSpanDays);
        List<LocalDate> dates = dateMath.expandInclusive(from, to, maxSpanDays);
        BatchLoadedRows rows = loadRowsForMasters(masterIds, from, to, true);

        Map<UUID, T> result = new LinkedHashMap<>();
        for (UUID masterId : masterIds) {
            LazyFoldedDays view = lazyFoldedDays(dates,
                    rows.overridesByMaster().getOrDefault(masterId, Map.of()),
                    rows.windowsByMaster().getOrDefault(masterId, List.of()),
                    rows.extrasByMaster().getOrDefault(masterId, Map.of()));
            T reduced = reducer.apply(masterId, view);
            // AFTER apply, never during: resolveEffectiveRangeBatch's List.copyOf(days) forces the
            // whole view from INSIDE the reducer and must keep working.
            view.markSpent();
            result.put(masterId, reduced);
        }
        return result;
    }

    /**
     * A {@code dates.size()}-element view whose element {@code i} is {@link #foldDate}'s verdict for
     * {@code dates.get(i)}, computed on first access and memoised. {@link AbstractList#iterator()}
     * walks it through {@link AbstractList#get(int)} in ascending order, which is what lets a
     * for-each with an early {@code return} stop the fold.
     *
     * <p>Request-scoped and single-threaded, like every other object on this path — the memo array
     * is deliberately unsynchronised. Each slot is written with the value {@link #foldDate} returns
     * for its own date, so even a racing writer could only store the same value twice.
     *
     * <p>One view per master, never shared: each call allocates its own {@code memo}, so one
     * master's early exit cannot leak a folded day into another's list. Pinned across THREE masters
     * by {@code SalonCatalogueBatchLoadIT}'s case 15c.
     */
    private LazyFoldedDays lazyFoldedDays(List<LocalDate> dates,
            Map<LocalDate, ScheduleException> overridesByDate, List<ScheduleTemplate> windows,
            Map<LocalDate, ExtraHoursDto> extrasByDate) {
        return new LazyFoldedDays(dates, overridesByDate, windows, extrasByDate);
    }

    /**
     * The lazily folding, memoised, single-use day view {@link #reduceEffectiveRangeBatch} hands its
     * reducer — see that method's javadoc for the laziness contract and for why
     * {@link #markSpent()} exists.
     */
    private final class LazyFoldedDays extends AbstractList<EffectiveDayResponse>
            implements SpanBoundedDays {

        private final List<LocalDate> dates;
        private final Map<LocalDate, ScheduleException> overridesByDate;
        private final List<ScheduleTemplate> windows;
        private final Map<LocalDate, ExtraHoursDto> extrasByDate;
        private final EffectiveDayResponse[] memo;
        private Duration longestPossibleSpan;
        private boolean spent;

        private LazyFoldedDays(List<LocalDate> dates,
                Map<LocalDate, ScheduleException> overridesByDate, List<ScheduleTemplate> windows,
                Map<LocalDate, ExtraHoursDto> extrasByDate) {
            this.dates = dates;
            this.overridesByDate = overridesByDate;
            this.windows = windows;
            this.extrasByDate = extrasByDate;
            this.memo = new EffectiveDayResponse[dates.size()];
        }

        /** Folds nothing, so it stays legal after the view is spent. */
        @Override
        public int size() {
            return memo.length;
        }

        @Override
        public EffectiveDayResponse get(int index) {
            if (spent) {
                throw new IllegalStateException(
                        "reduceEffectiveRangeBatch's day view is SPENT: the reducer has returned and"
                                + " the transaction that makes folding legal is closing, so reading"
                                + " index " + index + " of " + memo.length + " would dereference"
                                + " detached Hibernate proxies. The view must not escape the reducer"
                                + " — return the folded values (List.copyOf(days)) instead, exactly"
                                + " as resolveEffectiveRangeBatch does.");
            }
            EffectiveDayResponse folded = memo[index];
            if (folded == null) {
                folded = foldDate(dates.get(index), overridesByDate, windows, extrasByDate).day();
                memo[index] = folded;
            }
            return folded;
        }

        /**
         * B523 perf fix — read off the already-loaded rows, folding no day; memoised. Same spent rule
         * as {@link #get}: only legal while the reducer runs.
         */
        @Override
        public Duration longestPossibleSpan() {
            if (spent) {
                throw new IllegalStateException("reduceEffectiveRangeBatch's day view is SPENT");
            }
            if (longestPossibleSpan == null) {
                // No template, override or extra hours in the horizon: every date folds to NO_SCHEDULE, so
                // nothing can fit — an exact zero (no DST slack needed), which lets the gate skip the master
                // before folding a single day, whatever its shortest service duration.
                longestPossibleSpan = windows.isEmpty() && overridesByDate.isEmpty() && extrasByDate.isEmpty()
                        ? Duration.ZERO
                        : ScheduleSpanBound.longestPossibleSpan(
                                windows, overridesByDate.values(), extrasByDate.values());
            }
            return longestPossibleSpan;
        }

        /**
         * Read off the loaded rows, folding no day: the earliest template {@code validFrom}, override date or
         * extra-hours date bounds the first date that can resolve to anything but NO_SCHEDULE (a template
         * covers a date only from its {@code validFrom}; an override/extra only on its own date).
         */
        @Override
        public int firstScheduledIndex() {
            if (dates.isEmpty()) {
                return 0;
            }
            LocalDate earliest = null;
            for (ScheduleTemplate window : windows) {
                earliest = earlier(earliest, window.validFrom());
            }
            for (LocalDate date : overridesByDate.keySet()) {
                earliest = earlier(earliest, date);
            }
            for (LocalDate date : extrasByDate.keySet()) {
                earliest = earlier(earliest, date);
            }
            if (earliest == null) {
                return memo.length;
            }
            long offset = ChronoUnit.DAYS.between(dates.get(0), earliest);
            return (int) Math.max(0, Math.min(offset, memo.length));
        }

        private LocalDate earlier(LocalDate current, LocalDate candidate) {
            return current == null || candidate.isBefore(current) ? candidate : current;
        }

        /** Called by {@link #reduceEffectiveRangeBatch} once its reducer has returned. */
        private void markSpent() {
            this.spent = true;
        }
    }

    /**
     * The loading half shared by {@link #foldRange} (singleton {@code masterIds}) and
     * {@link #resolveEffectiveRangeBatch} (the real batch) — Phase 315 (D2). Bulk-loads every
     * requested master's overrides and overlapping templates over {@code [from, to]} in exactly TWO
     * statements, REGARDLESS of {@code masterIds.size()}, and groups each result set by
     * {@code master.id} so the per-master fold below can index in memory.
     *
     * <p>A master absent from {@code overridesByMaster} or {@code windowsByMaster} is a real,
     * expected shape (no override / no schedule row in the window), not an error — every reader below
     * uses {@code getOrDefault(masterId, <empty>)}, never a bare {@code get} (D3's #1 bug: absent ≠
     * empty). {@code LinkedHashMap} downstream collectors keep each master's rows in the query's own
     * {@code ORDER BY} order, which {@link #firstCovering} and the override {@code toMap} both depend
     * on (D4).
     */
    private BatchLoadedRows loadRowsForMasters(
            Collection<UUID> masterIds, LocalDate from, LocalDate to, boolean projectedTemplates) {
        Map<UUID, Map<LocalDate, ScheduleException>> overridesByMaster = scheduleExceptionRepository
                .findByMasterIdsAndDateBetweenWithIntervals(masterIds, from, to).stream()
                .collect(Collectors.groupingBy(
                        se -> se.getMaster().getId(),
                        LinkedHashMap::new,
                        Collectors.toMap(ScheduleException::getDate, e -> e, (a, b) -> a, LinkedHashMap::new)));
        Map<UUID, List<ScheduleTemplate>> windowsByMaster = projectedTemplates
                ? loadProjectedTemplates(masterIds, from, to)
                : loadEntityTemplates(masterIds, from, to);
        // Phase 562: one more statement for ALL masters' extras of the window (never one per master).
        Map<UUID, Map<LocalDate, ExtraHoursDto>> extrasByMaster = extraHoursRepository
                .findByMasterIdsAndDateBetween(masterIds, from, to).stream()
                .collect(Collectors.groupingBy(
                        e -> e.getMaster().getId(),
                        LinkedHashMap::new,
                        Collectors.toMap(ScheduleExtraHours::getDate, scheduleMapper::toExtraHoursDto,
                                (a, b) -> a, LinkedHashMap::new)));
        return new BatchLoadedRows(overridesByMaster, windowsByMaster, extrasByMaster);
    }

    /**
     * Entity templates ({@code WeeklySchedule} graph) — the single-master {@link #foldRange} path, whose
     * display variant ({@link #withWindow}) reads the covering entity's day windows.
     */
    private Map<UUID, List<ScheduleTemplate>> loadEntityTemplates(
            Collection<UUID> masterIds, LocalDate from, LocalDate to) {
        return weeklyScheduleRepository
                .findOverlappingRangeWithIntervalsByMasterIds(masterIds, from, to).stream()
                .collect(Collectors.groupingBy(
                        ws -> ws.getMaster().getId(), LinkedHashMap::new,
                        Collectors.mapping(this::entityTemplate, Collectors.toList())));
    }

    /**
     * Projected templates (B523 perf fix) — the batched {@link #reduceEffectiveRangeBatch} path: one
     * narrow {@code unnest} statement for the templates + intervals, and at most one more for the
     * discrete times (issued only when a fold first reads them). Same overlap predicate and same
     * {@code master, valid_from DESC, id} order as {@link #loadEntityTemplates}, so the fold picks the
     * same covering template and resolves the same days.
     */
    private Map<UUID, List<ScheduleTemplate>> loadProjectedTemplates(
            Collection<UUID> masterIds, LocalDate from, LocalDate to) {
        UUID[] ids = masterIds.stream().distinct().toArray(UUID[]::new);
        return ProjectedScheduleTemplates.byMaster(
                weeklyScheduleRepository.findTemplateIntervalRowsByMasterIds(ids, from, to),
                weeklyScheduleRepository::findTemplateTimeRowsByScheduleIds);
    }

    private ScheduleTemplate entityTemplate(WeeklySchedule schedule) {
        return new EntityScheduleTemplate(schedule, scheduleMapper);
    }

    /** Three batched, master-grouped result sets — see {@link #loadRowsForMasters}. */
    private record BatchLoadedRows(
            Map<UUID, Map<LocalDate, ScheduleException>> overridesByMaster,
            Map<UUID, List<ScheduleTemplate>> windowsByMaster,
            Map<UUID, Map<LocalDate, ExtraHoursDto>> extrasByMaster) {
    }

    /**
     * The per-master fold, extracted verbatim from the pre-315 {@code foldRange} body — Phase 315
     * (D1/D2). Identical precedence (override beats template beats gap) and identical helpers
     * ({@link #resolveFromOverride}, {@link #resolveFromTemplate}, {@link #firstCovering}), whether
     * called once (the single-master case) or once per master in a batch — one fold, never a second.
     */
    private List<ResolvedDay> foldDates(List<LocalDate> dates,
            Map<LocalDate, ScheduleException> overridesByDate, List<ScheduleTemplate> windows,
            Map<LocalDate, ExtraHoursDto> extrasByDate) {
        List<ResolvedDay> result = new ArrayList<>(dates.size());
        for (LocalDate date : dates) {
            result.add(foldDate(date, overridesByDate, windows, extrasByDate));
        }
        return result;
    }

    /**
     * The ONE date fold: override beats template beats gap. Extracted from {@link #foldDates}'s loop
     * body so {@link #lazyFoldedDays} can invoke it for a single date without duplicating the
     * precedence rule — the eager and short-circuiting paths are then the same method called a
     * different number of times, which is why their verdicts cannot diverge.
     */
    private ResolvedDay foldDate(LocalDate date,
            Map<LocalDate, ScheduleException> overridesByDate, List<ScheduleTemplate> windows,
            Map<LocalDate, ExtraHoursDto> extrasByDate) {
        // Phase 562: precedence is unchanged (override beats template beats gap) — the extras are merged on
        // top of whichever base it picks, by the one ExtraHoursMerger, never by a second precedence rule.
        ExtraHoursDto extra = extrasByDate.get(date);
        ScheduleException override = overridesByDate.get(date);
        if (override != null) {
            return ResolvedDay.of(resolveFromOverride(date, override), extra, override, null);
        }
        ScheduleTemplate covering = firstCovering(windows, date);
        return ResolvedDay.of(resolveFromTemplate(date, covering), extra, null, covering);
    }

    /**
     * A resolved day plus the entity that produced it. The entity is carried only so
     * {@link #withWindow} can read the display-only bounds off it without a second query; exactly one of
     * {@code override}/{@code covering} is non-null (and both are null for a {@code NO_SCHEDULE} date).
     */
    private record ResolvedDay(
            EffectiveDayResponse day, EffectiveDayResponse base, ExtraHoursDto extra,
            ScheduleException override, ScheduleTemplate covering) {

        /** {@code day} is the merged view; {@code base} the pre-merge day {@link #withWindow} decorates. */
        static ResolvedDay of(EffectiveDayResponse base, ExtraHoursDto extra,
                              ScheduleException override, ScheduleTemplate covering) {
            return new ResolvedDay(ExtraHoursMerger.apply(base, extra), base, extra, override, covering);
        }
    }

    /**
     * Phase 15.12: fills in the display-only working-window bounds of whichever source produced the day.
     * Purely additive — it copies an already-resolved day and sets two nullable fields; it never revisits
     * the availability decision.
     *
     * <p>Returns the day untouched (window {@code null}) whenever a window would be meaningless: no
     * intervals (day off / uncovered weekday / no schedule), or an EXPLICIT_TIMES day, whose discrete
     * times ARE the slot set and which has no window-with-breaks affordance. Reading the template branch
     * is what initializes the batch-fetched {@code dayWindows} collection — one query per fold, and only
     * on this path.
     */
    private EffectiveDayResponse withWindow(ResolvedDay resolved) {
        // The window belongs to the BASE (SCH-46: extras never carry one), so it is decorated onto the base
        // day and the extras are merged on top afterwards — the merged view is unaffected by the window.
        EffectiveDayResponse base = resolved.base();
        boolean explicitTimes = base.times() != null && !base.times().isEmpty();
        if (base.intervals().isEmpty() || explicitTimes) {
            return resolved.day();
        }
        EffectiveDayResponse windowed;
        if (resolved.override() != null) {
            windowed = scheduleMapper.toEffectiveDayWithWindow(base.date(), base.source(), base.intervals(),
                    resolved.override().getWindowStart(), resolved.override().getWindowEnd());
        } else if (resolved.covering() instanceof EntityScheduleTemplate covering) {
            // Only the entity path (foldRange) reaches here; a projected template carries no day windows.
            var window = scheduleMapper.findDayWindow(covering.schedule(), dateMath.isoDow(base.date()));
            windowed = scheduleMapper.toEffectiveDayWithWindow(base.date(), base.source(), base.intervals(),
                    window.map(WeeklyScheduleDayWindow::getWindowStart).orElse(null),
                    window.map(WeeklyScheduleDayWindow::getWindowEnd).orElse(null));
        } else {
            return resolved.day();
        }
        return ExtraHoursMerger.apply(windowed, resolved.extra());
    }

    // ---- Step 7 (Phase 15.11): CLIENT-safe boolean working-day resolver -----------------

    /**
     * CLIENT-facing calendar day-gating: for every date in {@code [from, to]} inclusive, whether the
     * master is working — boolean only, no hours/intervals/times. Reuses {@link #resolveEffectiveRange}
     * verbatim (same override/template/gap precedence, same {@code assertExpandable} range-cap guard —
     * not duplicated here) and reduces each {@link EffectiveDayResponse} via
     * {@link EffectiveDayResponse#isWorkingDay()} before it leaves the service layer, so no schedule
     * detail the {@code CLIENT} role is blocked from reading (see
     * {@link AuthorizationService#canReadMasterSchedule}) ever reaches the controller.
     *
     * <p><b>Caching (perf follow-up).</b> Pure function of its 3 params, mirroring
     * {@code SlotCalculationService#getAvailableSlots}: cached in {@code master-working-days}
     * (60 sec TTL, {@code sync=true} to collapse a thundering herd on a popular master when the entry
     * expires). Evicted by master prefix from {@link #evictSlotsAfterCommit} alongside
     * {@code available-slots} on every schedule write.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = "master-working-days", key = "{#masterId, #from, #to}", sync = true)
    public List<MasterWorkingDayResponse> getClientWorkingDays(UUID masterId, LocalDate from, LocalDate to) {
        // resolveEffectiveRange (the window-FREE variant), never resolveEffectiveRangeForDisplay: this
        // reduces to a boolean, so projecting the display-only window would load dayWindows purely to
        // throw it away (Phase 15.12). Calling the public reducer rather than foldRange directly costs
        // nothing — it is a one-line map over the same core — and keeps this a genuine "thin reducer over
        // resolveEffectiveRange", which is what MasterScheduleServiceTest stubs.
        return resolveEffectiveRange(masterId, from, to).stream()
                .map(day -> new MasterWorkingDayResponse(day.date(), day.isWorkingDay()))
                .toList();
    }

    // ---- Step 8 (Phase 23.x perf follow-up): short-circuiting boolean usability gate -----

    /**
     * Boolean equivalent of {@code getClientWorkingDays(masterId, from,
     * to).stream().anyMatch(MasterWorkingDayResponse::working)} that stops at the first working day
     * instead of materializing the full {@code [from, to]} projection first. {@link #getClientWorkingDays}
     * always resolves every date in the requested range via {@link #resolveEffectiveRange} before a
     * caller's {@code anyMatch} can short-circuit the final scan — so a whole-horizon booking check
     * paid the full horizon resolution even when the very first date was already a working day. This
     * method short-circuits the day-walk itself: it returns as soon as a working day is found.
     *
     * <p><b>Same resolver, identical verdict.</b> Not a parallel/divergent predicate — it bulk-loads the
     * exact same {@code overridesByDate}/{@code windows} data {@link #resolveEffectiveRange} loads, folds
     * each date via the exact same {@link #resolveFromOverride}/{@link #resolveFromTemplate}/
     * {@link #firstCovering} helpers, and reduces each result via the exact same
     * {@link EffectiveDayResponse#isWorkingDay()} that {@link #getClientWorkingDays} does. Because every
     * step is the same code, not a reimplementation, this returns {@code true} for a date range iff
     * {@code getClientWorkingDays(...).anyMatch(...)} would — for every schedule shape (no schedule, an
     * expired {@code valid_to}, a zero-interval template row, an EXPLICIT_TIMES-only day, a future-only
     * window). Only the loop control differs: an early {@code return true} instead of continuing to fold
     * every remaining date.
     *
     * <p><b>Caching.</b> Mirrors {@link #getClientWorkingDays}: cached in {@code master-usable-schedule}
     * (60 sec TTL, {@code sync=true} to collapse a thundering herd), keyed identically
     * {@code {#masterId, #from, #to}}, and evicted by master prefix from {@link #evictSlotsAfterCommit}
     * alongside {@code available-slots} and {@code master-working-days} on every schedule write.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = "master-usable-schedule", key = "{#masterId, #from, #to}", sync = true)
    public boolean hasUsableSchedule(UUID masterId, LocalDate from, LocalDate to) {
        dateMath.assertExpandable(from, to);
        List<LocalDate> dates = dateMath.expandInclusive(from, to);

        Map<LocalDate, ScheduleException> overridesByDate = scheduleExceptionRepository
                .findByMasterIdAndDateBetweenWithIntervals(masterId, from, to).stream()
                .collect(Collectors.toMap(ScheduleException::getDate, e -> e, (a, b) -> a));
        List<ScheduleTemplate> windows = weeklyScheduleRepository
                .findOverlappingRangeWithIntervals(masterId, from, to).stream()
                .map(this::entityTemplate)
                .toList();

        for (LocalDate date : dates) {
            ScheduleException override = overridesByDate.get(date);
            EffectiveDayResponse base = override != null
                    ? resolveFromOverride(date, override)
                    : resolveFromTemplate(date, firstCovering(windows, date));
            if (base.isWorkingDay()) {
                return true;
            }
        }
        // Phase 562: a date that carries only extra hours is a usable day too — looked up only when no base day
        // works. An extras row always has content, and any base-working date already returned above, so one
        // row in the window is enough.
        return !extraHoursRepository.findByMasterIdAndDateBetween(masterId, from, to).isEmpty();
    }

    // ---- resolver helpers ---------------------------------------------------------------

    private EffectiveDayResponse resolveFromOverride(LocalDate date, ScheduleException override) {
        if (scheduleMapper.isDayOff(override)) {
            return scheduleMapper.toEffectiveDay(
                    date, EffectiveDaySource.OVERRIDE_DAY_OFF, List.of());
        }
        // Phase 15.9: an EXPLICIT_TIMES custom-hours override (≥1 discrete-time row) projects its discrete
        // times AND a derived window [min..max] as the single interval, mirroring the EXPLICIT_TIMES
        // template day. Override precedence is preserved — this branch is reached only when an override
        // covers the date (template never consulted).
        List<LocalTime> times = scheduleMapper.toOverrideDiscreteTimes(override);
        if (!times.isEmpty()) {
            return scheduleMapper.toEffectiveDay(date, EffectiveDaySource.OVERRIDE_CUSTOM,
                    scheduleMapper.toDerivedWindow(times), times);
        }
        // Availability only — the display-only working window is layered on afterwards by #withWindow, and
        // only for the display path, so this core never touches the override's window columns.
        return scheduleMapper.toEffectiveDay(date, EffectiveDaySource.OVERRIDE_CUSTOM,
                scheduleMapper.toIntervalDtos(override.getIntervals()));
    }

    private EffectiveDayResponse resolveFromTemplate(LocalDate date, ScheduleTemplate covering) {
        if (covering == null) {
            return scheduleMapper.toEffectiveDay(date, EffectiveDaySource.NO_SCHEDULE, List.of());
        }
        int isoDow = dateMath.isoDow(date);
        // Phase 15.8: an EXPLICIT_TIMES day (≥1 discrete-time row) projects its discrete times AND a
        // derived window [min..max] as the single interval, so window-only consumers keep working.
        List<LocalTime> times = covering.discreteTimesForDay(isoDow);
        if (!times.isEmpty()) {
            return scheduleMapper.toEffectiveDay(
                    date, EffectiveDaySource.TEMPLATE, scheduleMapper.toDerivedWindow(times), times);
        }
        // Availability only — the display-only working window is layered on afterwards by #withWindow, and
        // only for the display path, so this core never initializes the LAZY dayWindows collection.
        List<WorkIntervalDto> intervals = covering.intervalsForDay(isoDow);
        return scheduleMapper.toEffectiveDay(date, EffectiveDaySource.TEMPLATE, intervals);
    }

    private ScheduleTemplate firstCovering(List<ScheduleTemplate> windows, LocalDate date) {
        return windows.stream()
                .filter(ws -> new DateRange(ws.validFrom(), ws.validTo()).contains(date))
                .findFirst()
                .orElse(null);
    }

    // ---- write helpers ------------------------------------------------------------------

    private Master loadActiveMaster(UUID masterId) {
        Master master = masterRepository.findByIdWithUserAndSalon(masterId)
                .orElseThrow(() -> new NotFoundException("Master not found"));
        if (!master.isActive()) {
            throw new BusinessException("Master is inactive");
        }
        return master;
    }

    private void assertEditable(LocalDate date) {
        if (!dateMath.isEditable(date)) {
            throw new BusinessException("Cannot edit a schedule for a past date");
        }
    }

    private WeeklySchedule resolveScheduleForUpsert(UUID scheduleId, Master master) {
        if (scheduleId == null) {
            return WeeklySchedule.builder().master(master).intervals(new ArrayList<>()).build();
        }
        WeeklySchedule schedule = weeklyScheduleRepository.findByIdWithIntervals(scheduleId)
                .orElseThrow(() -> new NotFoundException("Schedule not found"));
        if (!schedule.getMaster().getId().equals(master.getId())) {
            // Cross-master edit attempt — surface as not-found to avoid an existence oracle.
            throw new NotFoundException("Schedule not found");
        }
        return schedule;
    }

    /**
     * Phase 15.8: atomically rebuilds <em>both</em> day collections from the request, routing each day by
     * its mode. Because every upsert is a full replace, a day that flips mode (e.g. INTERVAL →
     * EXPLICIT_TIMES) naturally clears the opposite collection: an EXPLICIT_TIMES day contributes no
     * {@link WorkingInterval} and an INTERVAL day contributes no {@link DiscreteTime}, and both collections
     * are cleared before re-insert.
     */
    private void replaceDayCollections(WeeklySchedule schedule, List<WeeklyScheduleDayRequest> days) {
        schedule.getIntervals().clear();      // orphanRemoval queues DELETEs for the old interval rows
        schedule.getDiscreteTimes().clear();  // orphanRemoval queues DELETEs for the old discrete-time rows
        schedule.getDayWindows().clear();     // orphanRemoval queues DELETEs for the old day-window rows
        // Force the orphan DELETEs to the DB before re-inserting. With hibernate.order_inserts=true the
        // ActionQueue runs all INSERTs before all DELETEs, so a re-sent row whose unique key matches a
        // surviving old row would collide (23505: uq_working_intervals_no_dup /
        // uq_working_interval_times_no_dup / uq_day_window_per_day). Flushing here makes it
        // delete-before-insert.
        weeklyScheduleRepository.flush();

        for (WeeklyScheduleDayRequest day : days) {
            switch (day.effectiveMode()) {
                case INTERVAL -> {
                    addIntervals(schedule, day);
                    addDayWindow(schedule, day);
                }
                case EXPLICIT_TIMES -> addDiscreteTimes(schedule, day);
            }
        }
    }

    private void addIntervals(WeeklySchedule schedule, WeeklyScheduleDayRequest day) {
        if (day.intervals() == null) {
            return;
        }
        for (WorkIntervalDto dto : day.intervals()) {
            schedule.getIntervals().add(WorkingInterval.builder()
                    .schedule(schedule)
                    .dayOfWeek(day.dayOfWeek())
                    .startTime(zeroSeconds(dto.startTime()))
                    .endTime(zeroSeconds(dto.endTime()))
                    .build());
        }
    }

    /**
     * Phase 15.12: records the day's display-only working window, when the client sent one AND the day
     * actually has working intervals. {@link #resolveWindow} returns {@code null} for a day off (empty
     * interval list) and for an omitted window, so no row is written in either case — a window is never
     * synthesized from {@code min(start)..max(end)} (that would be indistinguishable from one the user
     * chose and would silently assert "this day has no edge-flush break").
     */
    private void addDayWindow(WeeklySchedule schedule, WeeklyScheduleDayRequest day) {
        WindowBounds window = resolveWindow(day.windowStart(), day.windowEnd(), day.intervals());
        if (window == null) {
            return;
        }
        schedule.getDayWindows().add(WeeklyScheduleDayWindow.builder()
                .schedule(schedule)
                .dayOfWeek(day.dayOfWeek())
                .windowStart(window.start())
                .windowEnd(window.end())
                .build());
    }

    private void addDiscreteTimes(WeeklySchedule schedule, WeeklyScheduleDayRequest day) {
        for (LocalTime time : normalizeDayTimes(day.times())) {
            schedule.getDiscreteTimes().add(DiscreteTime.builder()
                    .schedule(schedule)
                    .dayOfWeek(day.dayOfWeek())
                    .slotTime(time)
                    .build());
        }
    }

    private void replaceOverrideIntervals(ScheduleException override, List<WorkIntervalDto> intervals) {
        override.getIntervals().clear(); // orphanRemoval queues DELETEs for the old rows
        // Force the orphan DELETEs to the DB before re-inserting. With hibernate.order_inserts=true
        // the ActionQueue runs all INSERTs before all DELETEs, so a re-sent interval whose unique key
        // matches a surviving old row would collide (23505). Flushing here makes it delete-before-insert.
        scheduleExceptionRepository.flush();
        for (WorkIntervalDto dto : intervals) {
            override.getIntervals().add(ScheduleExceptionInterval.builder()
                    .exception(override)
                    .startTime(zeroSeconds(dto.startTime()))
                    .endTime(zeroSeconds(dto.endTime()))
                    .build());
        }
    }

    /**
     * Phase 15.9: atomically replaces an override's discrete-time rows. Mirrors
     * {@link #replaceOverrideIntervals}: clears the collection (orphanRemoval queues DELETEs) and flushes
     * before re-insert so a re-sent time whose unique key matches a surviving old row cannot collide
     * (23505: {@code uq_schedule_exception_times_no_dup}) under {@code hibernate.order_inserts=true}.
     * Times are seconds-zeroed, de-duplicated and ascending (shared {@link #normalizeDayTimes}).
     */
    private void replaceOverrideDiscreteTimes(ScheduleException override, List<LocalTime> times) {
        override.getDiscreteTimes().clear(); // orphanRemoval queues DELETEs for the old rows
        scheduleExceptionRepository.flush();
        for (LocalTime time : normalizeDayTimes(times)) {
            override.getDiscreteTimes().add(OverrideDiscreteTime.builder()
                    .exception(override)
                    .slotTime(time)
                    .build());
        }
    }

    // ---- validation ---------------------------------------------------------------------

    /**
     * B582: weekly-template write path only — runs {@link #validateDay} and translates its 400
     * {@link BusinessException} into {@code SCHEDULE_DAY_INVALID}. The underlying validators
     * ({@link #assertIntervalsNonOverlapping}, {@link #resolveWindow}, {@link #validateDayTimes}) are shared
     * with the override path and stay unchanged, so override bodies are byte-identical. The original message is
     * deliberately dropped (D1).
     */
    private void validateWeeklyDay(WeeklyScheduleDayRequest day) {
        try {
            validateDay(day);
        } catch (BusinessException ex) {
            throw new ScheduleValidationException(ScheduleErrorCode.SCHEDULE_DAY_INVALID);
        }
    }

    /**
     * Phase 15.8: validates one weekday by its mode. INTERVAL → interval non-overlap rules;
     * EXPLICIT_TIMES → discrete-time rules. Mode exclusivity (no intervals AND times on the same day) is a
     * DTO {@code @AssertTrue} invariant — here we trust {@link WeeklyScheduleDayRequest#effectiveMode()}.
     */
    private void validateDay(WeeklyScheduleDayRequest day) {
        switch (day.effectiveMode()) {
            case INTERVAL -> {
                assertIntervalsNonOverlapping(day.intervals());
                // Phase 15.12: fail before any collection is mutated. resolveWindow is pure, so
                // addDayWindow re-derives the same value later without re-validating side effects.
                resolveWindow(day.windowStart(), day.windowEnd(), day.intervals());
            }
            case EXPLICIT_TIMES -> validateDayTimes(day.times());
        }
    }

    /**
     * Phase 15.12: the validated, seconds-zeroed working window for one INTERVAL day, or {@code null} when
     * no window is to be stored.
     *
     * <p>The window is <b>display-only</b> metadata that lets the mobile editor rebuild a break sitting flush
     * against an edge of the working day (such a break leaves no gap between intervals, so gap
     * reconstruction loses it). It is NEVER consulted when computing availability — {@code intervals} stay
     * the single canonical source, and {@link #resolveEffectiveDay}/{@link #resolveEffectiveRange} (hence
     * {@code SlotCalculationService}) never read it.
     *
     * <p>Rules:
     * <ul>
     *   <li><b>Day off / no intervals</b> — the window carries no meaning; any supplied value is ignored and
     *       {@code null} is stored (never invented from {@code min(start)..max(end)}).</li>
     *   <li><b>Both omitted</b> — {@code null}; the legacy shape, behaves exactly as before 15.12.</li>
     *   <li><b>One of two</b> — rejected: a half-specified window is malformed input.</li>
     *   <li><b>Ordering</b> — {@code windowEnd > windowStart} strictly. No wraparound: the window inherits
     *       the locked no-cross-midnight interval contract (a night shift is two ISO-weekday rows).</li>
     *   <li><b>Containment</b> — {@code windowStart <= min(interval.startTime)} and
     *       {@code windowEnd >= max(interval.endTime)}: the window must contain every working interval,
     *       otherwise the derived {@code window MINUS intervals} break list would be nonsense.</li>
     * </ul>
     *
     * <p>This mirrors {@code WeeklyScheduleDayRequest#isWindowConsistent()} /
     * {@code ScheduleOverrideRequest#isWindowConsistent()} defensively (a malformed payload that reached the
     * service is still rejected) and adds the containment rule those declarative checks cannot express.
     */
    private WindowBounds resolveWindow(
            LocalTime windowStart, LocalTime windowEnd, List<WorkIntervalDto> intervals) {
        if (intervals == null || intervals.isEmpty()) {
            return null; // day off / no working time — a "working window" is not a thing here
        }
        if (windowStart == null && windowEnd == null) {
            return null;
        }
        if (windowStart == null || windowEnd == null) {
            throw new BusinessException(
                    "windowStart and windowEnd must both be provided or both omitted");
        }
        LocalTime start = zeroSeconds(windowStart);
        LocalTime end = zeroSeconds(windowEnd);
        if (!end.isAfter(start)) {
            throw new BusinessException("Working window end must be after its start");
        }
        LocalTime earliest = intervals.stream()
                .map(WorkIntervalDto::startTime).map(this::zeroSeconds)
                .min(Comparator.naturalOrder()).orElseThrow();
        LocalTime latest = intervals.stream()
                .map(WorkIntervalDto::endTime).map(this::zeroSeconds)
                .max(Comparator.naturalOrder()).orElseThrow();
        if (start.isAfter(earliest) || end.isBefore(latest)) {
            throw new BusinessException("Working window must contain every working interval of the day");
        }
        return new WindowBounds(start, end);
    }

    /** Phase 15.12: a validated, seconds-zeroed display-only working window. */
    private record WindowBounds(LocalTime start, LocalTime end) {
    }

    /**
     * Phase 15.8: an EXPLICIT_TIMES day must carry a non-empty, in-bounds list of discrete times within the
     * {@code ≤ MAX_DISCRETE_TIMES_PER_DAY} cap. De-duplication and ascending sort are applied on persist
     * (see {@link #normalizeDayTimes}); here we reject the empty/oversized cases that {@code @AssertTrue}
     * does not (a malformed payload that reached the service is defended in depth).
     */
    void validateDayTimes(List<LocalTime> times) {
        if (times == null || times.isEmpty()) {
            throw new BusinessException("An EXPLICIT_TIMES day must have at least one time");
        }
        if (normalizeDayTimes(times).size() > MAX_DISCRETE_TIMES_PER_DAY) {
            throw new BusinessException(
                    "A day may have at most " + MAX_DISCRETE_TIMES_PER_DAY + " discrete times");
        }
    }

    /** Seconds-zeroed, de-duplicated, ascending discrete times for one day. */
    List<LocalTime> normalizeDayTimes(List<LocalTime> times) {
        if (times == null) {
            return List.of();
        }
        return times.stream()
                .map(this::zeroSeconds)
                .distinct()
                .sorted()
                .toList();
    }

    /**
     * Phase 15.9: defence-in-depth mirror of the DTO {@code @AssertTrue} (a malformed payload that reached
     * the service is still rejected). A {@code DAY_OFF} carries neither intervals nor times; a
     * {@code CUSTOM_HOURS} override carries either intervals (INTERVAL) or a non-empty times list
     * (EXPLICIT_TIMES), never both. Mode-specific content rules reuse the shared 15.8 helpers.
     */
    private void validateOverrideConsistency(ScheduleOverrideRequest request) {
        boolean hasIntervals = request.intervals() != null && !request.intervals().isEmpty();
        boolean hasTimes = request.times() != null && !request.times().isEmpty();
        boolean ok = switch (request.kind()) {
            case DAY_OFF -> !hasIntervals && !hasTimes;
            case CUSTOM_HOURS -> switch (request.effectiveMode()) {
                case INTERVAL -> hasIntervals && !hasTimes;
                case EXPLICIT_TIMES -> hasTimes && !hasIntervals;
            };
        };
        if (!ok) {
            throw new BusinessException(
                    "DAY_OFF carries no intervals or times; CUSTOM_HOURS carries either intervals "
                            + "(INTERVAL) or a non-empty times list (EXPLICIT_TIMES), never both");
        }
        if (request.kind() == ScheduleExceptionKind.CUSTOM_HOURS) {
            switch (request.effectiveMode()) {
                case INTERVAL -> {
                    assertIntervalsNonOverlapping(request.intervals());
                    // Phase 15.12: fail before any collection is mutated. resolveWindow is pure, so
                    // upsertOverride re-derives the same value later without re-validating side effects.
                    resolveWindow(request.windowStart(), request.windowEnd(), request.intervals());
                }
                case EXPLICIT_TIMES -> validateDayTimes(request.times());
            }
        }
    }

    void assertIntervalsNonOverlapping(List<WorkIntervalDto> intervals) {
        if (intervals == null || intervals.isEmpty()) {
            return;
        }
        if (intervals.size() > MAX_INTERVALS_PER_DAY) {
            throw new BusinessException("A day may have at most " + MAX_INTERVALS_PER_DAY + " intervals");
        }
        // Defence in depth behind the element-level @NotNull on both request DTOs' interval lists. This
        // method (and resolveWindow, which runs right after it on both surfaces) dereferences every entry,
        // so a null element would NPE into a 500. The DTO constraint stops that at the HTTP boundary; this
        // stops it for callers that construct a request in-process and bypass @Valid entirely — i.e. the
        // schedule ITs. It is NOT what protects the conflict-preview flow: MasterController declares
        // @Valid on ScheduleOverrideRequest, and in any case ScheduleOverrideConflictService dereferences
        // the intervals in fullyCovers well before it calls upsertOverride, so this guard could not fire
        // first there. That path is covered by OverrideConflictQueryRequest's own element-level @NotNull.
        if (intervals.stream().anyMatch(Objects::isNull)) {
            throw new BusinessException("An interval must not be null");
        }
        List<WorkIntervalDto> sorted = intervals.stream()
                .sorted(Comparator.comparing(WorkIntervalDto::startTime))
                .toList();
        for (WorkIntervalDto dto : sorted) {
            if (!dto.endTime().isAfter(dto.startTime())) {
                throw new BusinessException("Interval end must be after its start");
            }
        }
        for (int i = 1; i < sorted.size(); i++) {
            // sorted by start, so an overlap exists iff the previous end is after this start
            if (sorted.get(i - 1).endTime().isAfter(sorted.get(i).startTime())) {
                throw new BusinessException("Intervals within a day must not overlap");
            }
        }
    }

    /**
     * Window overlap against the master's other schedules ({@code DateRange.overlaps}, null to = +∞).
     *
     * <p><b>MEDIUM-4 (TOCTOU).</b> Reads the master's existing schedules under a
     * {@code PESSIMISTIC_WRITE} row lock so two concurrent overlapping-window upserts for the same master
     * are serialized: the second transaction blocks on the lock until the first commits, then re-reads and
     * sees the freshly-inserted window — closing the check-then-insert race that previously let both commit.
     */
    private void assertNoWindowOverlap(UUID masterId, UUID editingScheduleId, DateRange candidate) {
        for (WeeklySchedule existing : weeklyScheduleRepository.findByMasterIdForUpdate(masterId)) {
            if (editingScheduleId != null && existing.getId().equals(editingScheduleId)) {
                continue; // the schedule being edited never conflicts with itself
            }
            DateRange existingRange = new DateRange(existing.getValidFrom(), existing.getValidTo());
            if (candidate.overlaps(existingRange)) {
                throw new ScheduleValidationException(ScheduleErrorCode.SCHEDULE_WINDOW_OVERLAP);
            }
        }
    }

    LocalTime zeroSeconds(LocalTime time) {
        return time.withSecond(0).withNano(0);
    }

    // ---- cache eviction (afterCommit, per-master prefix) --------------------------------

    /**
     * Evicts all five of the affected master's availability caches ({@link #SCHEDULE_WRITE_CACHES})
     * <b>after commit</b> so a parallel reader cannot repopulate stale availability mid-write (§F). A
     * schedule/override change can affect any service's slots for the master, so we evict by master prefix
     * (the cache key's first element is the masterId) rather than per
     * {@code (date, masterServiceId)}/{@code (from, to)} — bounded to one master, not blanket.
     *
     * <p><b>Off the request thread (Perf MEDIUM-3).</b> The five keyset scans (~5 500 key comparisons) used
     * to run synchronously on the committing thread. They are now submitted to {@code cacheEvictionExecutor}
     * from inside the same {@code afterCommit} hook — so ordering is unchanged (never before commit), but a
     * schedule write no longer pays for the scan. The scan logic itself lives in the shared
     * {@link MasterCachePrefixEvictor} (it was duplicated verbatim here and in
     * {@code SlotCalculationService}).
     *
     * <p><b>Salon catalogue (perf/security #2).</b> A schedule change can flip whether a master has any
     * free future slot, so it can add/remove a service from the master's SALON catalogue. When the master
     * belongs to a salon ({@code master.salon} — JOIN-FETCHed by {@code loadActiveMaster}), the salon's
     * {@code salon-service-catalog} entry is evicted too; an independent master (null salon) owns no salon
     * catalogue entry. The salon id is captured before the callback, not read from the entity afterCommit.
     *
     * <p><b>Discovery search is NOT cleared here.</b> Search lists only masters with a schedule, but
     * most schedule writes (a day off, a second interval, a moved window) leave that verdict as it
     * was; the write paths bracket their mutation with {@link MasterSearchVisibilityGuard} instead,
     * which clears search only when the master's verdict actually flips (audit 2026-10-05, finding 1).
     */
    void evictSlotsAfterCommit(Master master) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        UUID masterId = master.getId();
        UUID salonId = master.getSalon() != null ? master.getSalon().getId() : null;
        // The slug is already on the loaded master: no lookup query.
        masterProfileCacheEvictor.evictBookingSlugInfoBySlugAfterCommit(master.getBookingSlug());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cacheEvictor.evictByMasterPrefix(masterId, SCHEDULE_WRITE_CACHES);
                if (salonId != null) {
                    salonCatalogCacheEvictor.evict(salonId);
                }
            }
        });
    }
}
