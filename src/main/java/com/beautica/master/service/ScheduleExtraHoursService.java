package com.beautica.master.service;

import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ExtraModeMismatchException;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.ExtraHoursDto;
import com.beautica.master.dto.ExtraHoursRequest;
import com.beautica.master.dto.ExtraHoursResponse;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.ScheduleExtraHours;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.master.repository.ScheduleExtraHoursRepository;
import com.beautica.master.service.ExtraHoursMerger.AvailableDay;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Phase 561: «додаткові години» — hours ADDED to one date of one master, stored apart from overrides and weekly
 * templates (SCH-42, SCH-D11). Owns validation, canonicalisation ({@code requested − base}, merge of adjacent
 * windows) and persistence of the extras; the merge INTO availability is {@link ExtraHoursMerger}'s (B562).
 *
 * <p><b>Why PUT/DELETE are not orchestrated here.</b> Replacing or removing extras can strand
 * {@code CONFIRMED} bookings, which needs the booking-side conflict machinery. That orchestration is the
 * existing {@code com.beautica.booking.service.ScheduleOverrideConflictService} (one service, one advisory
 * lock, one decline budget — REUSE-FIRST), which calls the write primitives below in the same transaction. This
 * class therefore depends on neither booking nor that service (the edge booking → master cannot cycle).
 * {@code /add} only adds, so it never conflicts and is served here directly (SCH-43).
 *
 * <p><b>Ownership / IDOR.</b> Every write resolves the master and enforces schedule-management authority
 * through {@link MasterScheduleService#requireScheduleManagementAuthority} — the repository finders are
 * unscoped. Reads rely on the controller's {@code canReadMasterSchedule} gate, like the override list.
 *
 * <p><b>Caps</b> (≤ 6 windows / ≤ 24 times) are checked on the MERGED day (base ∪ extras) at write time only
 * and never re-validated later: a later base change never truncates extras (nothing is silently lost).
 */
@Service
@RequiredArgsConstructor
public class ScheduleExtraHoursService {

    private static final int MIN_WINDOW_MINUTES = 15;
    private static final int BOUNDARY_MINUTES = 5;
    private static final LocalTime LAST_MINUTE_OF_DAY = LocalTime.of(23, 59);

    private final ScheduleExtraHoursRepository extraHoursRepository;
    private final MasterScheduleService masterScheduleService;
    private final ScheduleDateMath dateMath;
    private final ScheduleMapper scheduleMapper;
    // B562 Scope 8: extras can flip a master's search/roster bookability, so every write brackets its mutation
    // with the same capture -> clearSearchCachesIfFlipped the schedule writes use.
    private final MasterSearchVisibilityGuard searchVisibilityGuard;

    /**
     * The availability of one date before and after an intended change of its extras — what the conflict scan
     * compares: a booking is stranded iff the {@code current} day covers it and the {@code intended} day does not.
     */
    public record ExtraHoursChange(AvailableDay current, AvailableDay intended) {
    }

    // ---- reads --------------------------------------------------------------------------

    /** Every date's stored extras within {@code [from, to]} (≤ 366 days — SCH-07), ascending by date. */
    @Transactional(readOnly = true)
    public List<ExtraHoursResponse> listExtraHours(UUID masterId, LocalDate from, LocalDate to) {
        dateMath.assertExpandable(from, to);
        return extraHoursRepository.findByMasterIdAndDateBetween(masterId, from, to).stream()
                .map(scheduleMapper::toExtraHoursResponse)
                .toList();
    }

    /** The stored extras of one date, if any. */
    @Transactional(readOnly = true)
    public Optional<ExtraHoursDto> findExtras(UUID masterId, LocalDate date) {
        return extraHoursRepository.findByMasterIdAndDate(masterId, date).map(scheduleMapper::toExtraHoursDto);
    }

    /**
     * The stored extras ENTITY of one date (managed in the caller's transaction), for the override-write hook:
     * the caller loads it once and hands it to {@link #deleteExtraHoursWithinOverrideWrite(ScheduleExtraHours)},
     * so the write pays one select + one delete instead of a second re-select.
     */
    @Transactional(readOnly = true)
    public Optional<ScheduleExtraHours> findStoredExtras(UUID masterId, LocalDate date) {
        return extraHoursRepository.findByMasterIdAndDate(masterId, date);
    }

    /** The stored extras of every date within {@code [from, to]} in ONE statement, keyed by date. */
    @Transactional(readOnly = true)
    public Map<LocalDate, ExtraHoursDto> findExtrasInRange(UUID masterId, LocalDate from, LocalDate to) {
        return extraHoursRepository.findByMasterIdAndDateBetween(masterId, from, to).stream()
                .collect(Collectors.toMap(ScheduleExtraHours::getDate, scheduleMapper::toExtraHoursDto,
                        (a, b) -> a, LinkedHashMap::new));
    }

    // ---- add (booking-flow editor, never conflicts) --------------------------------------

    /**
     * «Додати години» (SCH-43): stores only the part of the request the date's BASE does not already offer,
     * merged into the existing extras. Returns the date's resolved day (base fields + merged view).
     * Idempotent: a request fully inside the base stores nothing and returns the unchanged day.
     *
     * <p><b>Callers hold the per-master advisory lock.</b> This is a read-merge-write of the date's single
     * row, so two concurrent adds must not interleave (a lost update, or a 23505 on the first insert). The lock
     * is taken by {@code ScheduleOverrideConflictService#addExtraHoursUnderLock} — the booking-side owner of
     * that lock — exactly as it is for replace/delete.
     */
    @Transactional
    public EffectiveDayResponse addExtraHours(
            UUID actorId, UUID masterId, LocalDate date, AddExtraHoursRequest request) {
        Master master = masterScheduleService.requireScheduleManagementAuthority(actorId, masterId);
        assertDateAllowed(date);
        ExtraHoursDto requested = validatedRequest(request.mode(), request.intervals(), request.times());

        EffectiveDayResponse baseDay = masterScheduleService.resolveBaseDay(masterId, date);
        AvailableDay base = ExtraHoursMerger.baseOf(baseDay);
        assertModeMatchesBase(requested.mode(), base);
        Optional<ScheduleExtraHours> existing = extraHoursRepository.findByMasterIdAndDate(masterId, date);
        ExtraHoursDto existingDto = existing.map(scheduleMapper::toExtraHoursDto).orElse(null);
        if (existingDto != null) {
            assertSameMode(requested.mode(), existingDto.mode());
        }

        ExtraHoursDto toStore = subtractBase(requested, base);
        if (toStore.isEmpty()) {
            return ExtraHoursMerger.apply(baseDay, existingDto);
        }
        ExtraHoursDto stored = union(existingDto, toStore);
        assertMergedCaps(base, stored);
        persist(master, existing, date, actorId, stored);
        return ExtraHoursMerger.apply(baseDay, stored);
    }

    // ---- replace / delete primitives (called by ScheduleOverrideConflictService) ---------

    /**
     * Everything a {@code PUT /extra-hours/{date}} needs, resolved ONCE: the validated, canonical request
     * ({@code stored}), the date's availability before/after for the conflict scan, and the loaded row to
     * overwrite — so the write after the scan resolves neither the day nor the row a second time.
     */
    public record ReplacePlan(
            ExtraHoursChange change, ExtraHoursDto stored, Optional<ScheduleExtraHours> existing) {
    }

    /**
     * Plans {@code PUT /extra-hours/{date}}: validates the request completely (date, shape, windows, mode
     * against the base, caps on the merged day), then answers the date's availability before and after, for
     * the conflict scan. Writes nothing.
     */
    @Transactional(readOnly = true)
    public ReplacePlan planReplace(
            UUID masterId, LocalDate date, WeekdayMode mode, List<WorkIntervalDto> intervals, List<LocalTime> times) {
        assertDateAllowed(date);
        ExtraHoursDto requested = canonicalExtras(validatedRequest(mode, intervals, times));
        AvailableDay base = ExtraHoursMerger.baseOf(masterScheduleService.resolveBaseDay(masterId, date));
        assertModeMatchesBase(requested.mode(), base);
        assertMergedCaps(base, requested);
        Optional<ScheduleExtraHours> existing = extraHoursRepository.findByMasterIdAndDate(masterId, date);
        ExtraHoursChange change = new ExtraHoursChange(
                ExtraHoursMerger.merge(base, existing.map(scheduleMapper::toExtraHoursDto).orElse(null)),
                ExtraHoursMerger.merge(base, requested));
        return new ReplacePlan(change, requested, existing);
    }

    /**
     * Plans a removal (or, for the preview, an arbitrary intended set): the date's current merged availability
     * and the one that results. {@code intended == null} (or empty) means "no extras". Applies no validation —
     * the preview must answer for whatever the editor is about to send; the write validates.
     */
    @Transactional(readOnly = true)
    public ExtraHoursChange planChange(UUID masterId, LocalDate date, ExtraHoursDto intended) {
        AvailableDay base = ExtraHoursMerger.baseOf(masterScheduleService.resolveBaseDay(masterId, date));
        ExtraHoursDto current = extraHoursRepository.findByMasterIdAndDate(masterId, date)
                .map(scheduleMapper::toExtraHoursDto).orElse(null);
        return new ExtraHoursChange(ExtraHoursMerger.merge(base, current), ExtraHoursMerger.merge(base, intended));
    }

    /**
     * Writes a {@link #planReplace planned} replacement: the date's extras become exactly {@code plan.stored()}
     * (D2 — what the editor gave, not {@code requested − base}). The caller has authorized {@code master}, taken
     * the lock and judged stranded bookings; nothing is resolved again here.
     */
    @Transactional
    public ExtraHoursResponse replaceExtraHours(Master master, UUID actorId, LocalDate date, ReplacePlan plan) {
        ScheduleExtraHours saved = persist(master, plan.existing(), date, actorId, plan.stored());
        return scheduleMapper.toExtraHoursResponse(saved);
    }

    /**
     * Deletes the date's extras if present (idempotent) and evicts the master's slot caches after commit when
     * something was removed, bracketed by the search-visibility recheck.
     *
     * @return whether a row existed
     */
    @Transactional
    public boolean deleteExtraHours(UUID actorId, UUID masterId, LocalDate date) {
        Master master = masterScheduleService.requireScheduleManagementAuthority(actorId, masterId);
        if (!dateMath.isEditable(date)) {
            throw new BusinessException("Cannot edit extra hours for a past date");
        }
        Optional<ScheduleExtraHours> existing = extraHoursRepository.findByMasterIdAndDate(masterId, date);
        if (existing.isPresent()) {
            MasterSearchVisibilityGuard.Snapshot searchBefore = searchVisibilityGuard.capture(List.of(masterId));
            extraHoursRepository.delete(existing.get());
            searchVisibilityGuard.clearSearchCachesIfFlipped(searchBefore);
            masterScheduleService.evictSlotsAfterCommit(master);
        }
        return existing.isPresent();
    }

    /**
     * The D7 step of a {@code DAY_OFF} override write: removes the date's extras INSIDE that write's single
     * capture/flip pair and single cache eviction (see
     * {@link MasterScheduleService#upsertOverride(UUID, UUID, com.beautica.master.dto.ScheduleOverrideRequest, Runnable)}),
     * so it neither authorizes, captures, flips nor evicts on its own. Only that hook may call it.
     */
    @Transactional
    public void deleteExtraHoursWithinOverrideWrite(ScheduleExtraHours stored) {
        extraHoursRepository.delete(stored);
    }

    // ---- validation ---------------------------------------------------------------------

    /** The date must be today or later (SCH-06) and within the 2-year far-future cap. */
    private void assertDateAllowed(LocalDate date) {
        dateMath.assertWithinBounds(date, date);
    }

    /**
     * Shape + per-window validation of a request, returning its normalised (seconds-zeroed, sorted, de-duplicated)
     * form. Windows: inside the day, {@code end > start}, ≥ 15 min, on 5-minute boundaries, no overlap among
     * themselves; times: non-empty, on 5-minute boundaries. The ≤ 6 / ≤ 24 caps are checked on the merged day.
     */
    private ExtraHoursDto validatedRequest(
            WeekdayMode mode, List<WorkIntervalDto> intervals, List<LocalTime> times) {
        if (mode == null) {
            throw new BusinessException("Mode is required");
        }
        return switch (mode) {
            case INTERVAL -> {
                if (times != null && !times.isEmpty()) {
                    throw new BusinessException("INTERVAL extra hours carry no times");
                }
                yield new ExtraHoursDto(mode, validatedWindows(intervals), List.of());
            }
            case EXPLICIT_TIMES -> {
                if (intervals != null && !intervals.isEmpty()) {
                    throw new BusinessException("EXPLICIT_TIMES extra hours carry no intervals");
                }
                yield new ExtraHoursDto(mode, List.of(), validatedTimes(times));
            }
        };
    }

    private List<WorkIntervalDto> validatedWindows(List<WorkIntervalDto> intervals) {
        if (intervals == null || intervals.isEmpty()) {
            throw new BusinessException("Extra hours need at least one interval");
        }
        masterScheduleService.assertIntervalsNonOverlapping(intervals);
        List<WorkIntervalDto> normalised = new ArrayList<>(intervals.size());
        for (WorkIntervalDto window : intervals) {
            LocalTime start = masterScheduleService.zeroSeconds(window.startTime());
            LocalTime end = masterScheduleService.zeroSeconds(window.endTime());
            if (end.isAfter(LAST_MINUTE_OF_DAY)) {
                throw new BusinessException("Extra hours must end by 23:59");
            }
            if (!onBoundary(start) || !onBoundary(end)) {
                throw new BusinessException("Extra hours must start and end on a 5-minute boundary");
            }
            if (Duration.between(start, end).toMinutes() < MIN_WINDOW_MINUTES) {
                throw new BusinessException("An extra-hours interval must be at least 15 minutes long");
            }
            normalised.add(new WorkIntervalDto(start, end));
        }
        return normalised;
    }

    private List<LocalTime> validatedTimes(List<LocalTime> times) {
        masterScheduleService.validateDayTimes(times);
        List<LocalTime> normalised = masterScheduleService.normalizeDayTimes(times);
        if (!normalised.stream().allMatch(this::onBoundary)) {
            throw new BusinessException("Extra hours must be on a 5-minute boundary");
        }
        return normalised;
    }

    private boolean onBoundary(LocalTime time) {
        return time.getMinute() % BOUNDARY_MINUTES == 0;
    }

    /** A working base (windows or times) fixes the extras' mode — one familiar editor, no mixed UI (D3). */
    private void assertModeMatchesBase(WeekdayMode mode, AvailableDay base) {
        if (base.isEmpty()) {
            return;
        }
        WeekdayMode baseMode = base.times().isEmpty() ? WeekdayMode.INTERVAL : WeekdayMode.EXPLICIT_TIMES;
        if (mode != baseMode) {
            throw new ExtraModeMismatchException();
        }
    }

    private void assertSameMode(WeekdayMode requested, WeekdayMode stored) {
        if (requested != stored) {
            throw new ExtraModeMismatchException();
        }
    }

    /** Caps on the merged day: ≤ 6 windows, ≤ 24 times (reuses the override/template validators). */
    private void assertMergedCaps(AvailableDay base, ExtraHoursDto extras) {
        AvailableDay merged = ExtraHoursMerger.merge(base, extras);
        masterScheduleService.assertIntervalsNonOverlapping(merged.intervals());
        if (!merged.times().isEmpty()) {
            masterScheduleService.validateDayTimes(merged.times());
        }
    }

    // ---- canonicalisation ---------------------------------------------------------------

    /** {@code requested − base}: only what the base does not already offer is stored by {@code /add}. */
    private ExtraHoursDto subtractBase(ExtraHoursDto requested, AvailableDay base) {
        if (requested.mode() == WeekdayMode.EXPLICIT_TIMES) {
            return new ExtraHoursDto(requested.mode(), List.of(),
                    ExtraHoursMerger.subtractTimes(requested.times(), base.times()));
        }
        return new ExtraHoursDto(requested.mode(),
                ExtraHoursMerger.subtract(requested.intervals(), base.intervals()), List.of());
    }

    /** {@code existing ∪ added}, canonical (adjacent / overlapping windows merged, times de-duplicated). */
    private ExtraHoursDto union(ExtraHoursDto existing, ExtraHoursDto added) {
        if (existing == null) {
            return canonicalExtras(added);
        }
        if (added.mode() == WeekdayMode.EXPLICIT_TIMES) {
            TreeSet<LocalTime> times = new TreeSet<>(existing.times());
            times.addAll(added.times());
            return new ExtraHoursDto(added.mode(), List.of(), List.copyOf(times));
        }
        List<WorkIntervalDto> windows = new ArrayList<>(existing.intervals());
        windows.addAll(added.intervals());
        return new ExtraHoursDto(added.mode(), ExtraHoursMerger.canonical(windows), List.of());
    }

    private ExtraHoursDto canonicalExtras(ExtraHoursDto extras) {
        if (extras.mode() == WeekdayMode.EXPLICIT_TIMES) {
            return new ExtraHoursDto(extras.mode(), List.of(), List.copyOf(new TreeSet<>(extras.times())));
        }
        return new ExtraHoursDto(extras.mode(), ExtraHoursMerger.canonical(extras.intervals()), List.of());
    }

    // ---- persistence --------------------------------------------------------------------

    /**
     * Writes {@code stored} as the date's whole extras set: creates the row, or clears and refills the existing
     * one. The flush between clear and refill orders the orphan DELETEs ahead of the re-INSERTs, so a re-sent
     * window/time whose unique key matches a surviving old row cannot collide (23505) under
     * {@code hibernate.order_inserts=true} — the same reason the override replace flushes.
     */
    private ScheduleExtraHours persist(
            Master master, Optional<ScheduleExtraHours> existing, LocalDate date, UUID actorId,
            ExtraHoursDto stored) {
        MasterSearchVisibilityGuard.Snapshot searchBefore = searchVisibilityGuard.capture(List.of(master.getId()));
        ScheduleExtraHours row = existing.orElseGet(() -> ScheduleExtraHours.of(master, date, actorId));
        row.clearChildren();
        extraHoursRepository.flush();
        row.changeMode(stored.mode());
        for (WorkIntervalDto window : stored.intervals()) {
            row.addInterval(window.startTime(), window.endTime());
        }
        for (LocalTime time : stored.times()) {
            row.addTime(time);
        }
        ScheduleExtraHours saved = extraHoursRepository.save(row);
        searchVisibilityGuard.clearSearchCachesIfFlipped(searchBefore);
        masterScheduleService.evictSlotsAfterCommit(master);
        return Objects.requireNonNull(saved);
    }
}
