package com.beautica.master.service;

import com.beautica.common.security.AuthorizationService;
import com.beautica.common.cache.MasterCachePrefixEvictor;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.EffectiveDaySource;
import com.beautica.master.dto.MasterWorkingDayResponse;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.repository.MasterRepository;
import com.beautica.master.repository.ScheduleExceptionRepository;
import com.beautica.master.repository.WeeklyScheduleRepository;
import com.beautica.master.dto.WeeklyScheduleRequest;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.WeeklySchedule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link MasterScheduleService#getClientWorkingDays}, the Phase 15.11 CLIENT-safe
 * calendar day-gating projection.
 *
 * <p>{@code getClientWorkingDays} is a thin reducer over {@link MasterScheduleService#resolveEffectiveRange}
 * (per the anti-bug playbook §E, the range-cap guard must not be duplicated). These tests spy the real
 * service — collaborators are all mocked, but {@code resolveEffectiveRange} itself is stubbed on the spy
 * so the test pins the boolean-mapping contract in isolation from the resolver's own (separately tested)
 * override/template/gap precedence logic.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MasterScheduleService.getClientWorkingDays")
class MasterScheduleServiceTest {

    private static final UUID MASTER_ID = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 7, 6);

    @Mock
    private WeeklyScheduleRepository weeklyScheduleRepository;

    @Mock
    private ScheduleExceptionRepository scheduleExceptionRepository;

    @Mock
    private MasterRepository masterRepository;

    @Mock
    private ScheduleDateMath dateMath;

    @Mock
    private AuthorizationService authz;

    @Mock
    private ScheduleMapper scheduleMapper;

    @Mock
    private MasterCachePrefixEvictor cacheEvictor;

    @Mock
    private com.beautica.service.service.SalonCatalogCacheEvictor salonCatalogCacheEvictor;

    @Mock
    private com.beautica.common.cache.MasterProfileCacheEvictor masterProfileCacheEvictor;

    @Mock
    private com.beautica.master.service.MasterSearchVisibilityGuard searchVisibilityGuard;

    @Mock
    private com.beautica.master.repository.ScheduleExtraHoursRepository extraHoursRepository;

    private MasterScheduleService spyService() {
        return spy(new MasterScheduleService(weeklyScheduleRepository, scheduleExceptionRepository,
                masterRepository, dateMath, authz, scheduleMapper, cacheEvictor, masterProfileCacheEvictor, salonCatalogCacheEvictor,
                searchVisibilityGuard, extraHoursRepository));
    }

    @Test
    @DisplayName("should_mapWorkingTrue_when_sourceIsTemplateWithIntervals")
    void should_mapWorkingTrue_when_sourceIsTemplateWithIntervals() {
        MasterScheduleService service = spyService();
        EffectiveDayResponse day = new EffectiveDayResponse(DATE, EffectiveDaySource.TEMPLATE,
                List.of(new WorkIntervalDto(LocalTime.of(9, 0), LocalTime.of(17, 0))));
        doReturn(List.of(day)).when(service).resolveEffectiveRange(MASTER_ID, DATE, DATE);

        List<MasterWorkingDayResponse> result = service.getClientWorkingDays(MASTER_ID, DATE, DATE);

        assertThat(result).containsExactly(new MasterWorkingDayResponse(DATE, true));
    }

    @Test
    @DisplayName("should_mapWorkingFalse_when_sourceIsTemplateWithNoIntervalsForThatWeekday")
    void should_mapWorkingFalse_when_sourceIsTemplateWithNoIntervalsForThatWeekday() {
        // A weekly window can cover the date (source == TEMPLATE) while that specific ISO weekday has no
        // defined interval — intervals is empty AND times is null (the pre-15.8 3-arg constructor).
        // isWorkingDay() must null-check `times` here rather than assume a non-null list.
        MasterScheduleService service = spyService();
        EffectiveDayResponse day = new EffectiveDayResponse(DATE, EffectiveDaySource.TEMPLATE, List.of());
        doReturn(List.of(day)).when(service).resolveEffectiveRange(MASTER_ID, DATE, DATE);

        List<MasterWorkingDayResponse> result = service.getClientWorkingDays(MASTER_ID, DATE, DATE);

        assertThat(result).containsExactly(new MasterWorkingDayResponse(DATE, false));
    }

    @Test
    @DisplayName("should_mapWorkingTrue_when_sourceIsOverrideCustomWithIntervals")
    void should_mapWorkingTrue_when_sourceIsOverrideCustomWithIntervals() {
        MasterScheduleService service = spyService();
        EffectiveDayResponse day = new EffectiveDayResponse(DATE, EffectiveDaySource.OVERRIDE_CUSTOM,
                List.of(new WorkIntervalDto(LocalTime.of(10, 0), LocalTime.of(14, 0))));
        doReturn(List.of(day)).when(service).resolveEffectiveRange(MASTER_ID, DATE, DATE);

        List<MasterWorkingDayResponse> result = service.getClientWorkingDays(MASTER_ID, DATE, DATE);

        assertThat(result).containsExactly(new MasterWorkingDayResponse(DATE, true));
    }

    @Test
    @DisplayName("should_mapWorkingFalse_when_sourceIsOverrideDayOff")
    void should_mapWorkingFalse_when_sourceIsOverrideDayOff() {
        MasterScheduleService service = spyService();
        EffectiveDayResponse day =
                new EffectiveDayResponse(DATE, EffectiveDaySource.OVERRIDE_DAY_OFF, List.of());
        doReturn(List.of(day)).when(service).resolveEffectiveRange(MASTER_ID, DATE, DATE);

        List<MasterWorkingDayResponse> result = service.getClientWorkingDays(MASTER_ID, DATE, DATE);

        assertThat(result).containsExactly(new MasterWorkingDayResponse(DATE, false));
    }

    @Test
    @DisplayName("should_mapWorkingFalse_when_sourceIsNoSchedule")
    void should_mapWorkingFalse_when_sourceIsNoSchedule() {
        MasterScheduleService service = spyService();
        EffectiveDayResponse day = new EffectiveDayResponse(DATE, EffectiveDaySource.NO_SCHEDULE, List.of());
        doReturn(List.of(day)).when(service).resolveEffectiveRange(MASTER_ID, DATE, DATE);

        List<MasterWorkingDayResponse> result = service.getClientWorkingDays(MASTER_ID, DATE, DATE);

        assertThat(result).containsExactly(new MasterWorkingDayResponse(DATE, false));
    }

    @Test
    @DisplayName("should_preserveOrderAndDates_when_rangeSpansMultipleDays")
    void should_preserveOrderAndDates_when_rangeSpansMultipleDays() {
        MasterScheduleService service = spyService();
        LocalDate to = DATE.plusDays(1);
        EffectiveDayResponse day1 = new EffectiveDayResponse(DATE, EffectiveDaySource.TEMPLATE,
                List.of(new WorkIntervalDto(LocalTime.of(9, 0), LocalTime.of(17, 0))));
        EffectiveDayResponse day2 =
                new EffectiveDayResponse(to, EffectiveDaySource.OVERRIDE_DAY_OFF, List.of());
        doReturn(List.of(day1, day2)).when(service).resolveEffectiveRange(MASTER_ID, DATE, to);

        List<MasterWorkingDayResponse> result = service.getClientWorkingDays(MASTER_ID, DATE, to);

        assertThat(result).containsExactly(
                new MasterWorkingDayResponse(DATE, true),
                new MasterWorkingDayResponse(to, false));
    }

    // ── reduceEffectiveRangeBatch — the 2026-09-15 fold bound (perf MEDIUM-3 / security MEDIUM) ──

    /**
     * The gate answers a boolean and stops at the first bookable day, but until the bound existed it
     * was handed a fully materialised {@code MAX_DAYS_AHEAD + 1} = 181-day projection PER MASTER
     * first. This pins the primitive that fixed it: the reducer's day list folds on access, so a
     * reducer that reads element 0 and returns costs exactly ONE
     * {@code ScheduleMapper#toEffectiveDay} — the fold's sole allocator of an
     * {@link EffectiveDayResponse} — not 181.
     */
    @Test
    @DisplayName("should_foldLazily_when_theReducerStopsAtTheFirstDay")
    void should_foldLazily_when_theReducerStopsAtTheFirstDay() {
        MasterScheduleService service = stubbedHorizon();

        Map<UUID, LocalDate> firstDates = service.reduceEffectiveRangeBatch(
                List.of(MASTER_ID), DATE, DATE.plusDays(HORIZON_DAYS - 1),
                (masterId, days) -> days.get(0).date());

        assertThat(firstDates).containsExactly(Map.entry(MASTER_ID, DATE));
        verify(scheduleMapper, times(1)).toEffectiveDay(any(), any(), anyList());
    }

    /**
     * A master with no template, override or extra hours in the horizon: the view reports an exact zero span and
     * a first-scheduled index past the end, so the free-slot gate skips it without folding a single date.
     */
    @Test
    @DisplayName("should_reportZeroSpanAndSkipEveryDay_when_theMasterHasNoScheduleRows")
    void should_reportZeroSpanAndSkipEveryDay_when_theMasterHasNoScheduleRows() {
        LocalDate to = DATE.plusDays(HORIZON_DAYS - 1);
        when(dateMath.expandInclusive(DATE, to, ScheduleDateMath.MAX_EXPANSION_SPAN_DAYS)).thenReturn(horizon());
        when(scheduleExceptionRepository.findByMasterIdsAndDateBetweenWithIntervals(
                List.of(MASTER_ID), DATE, to)).thenReturn(List.of());
        when(weeklyScheduleRepository.findTemplateIntervalRowsByMasterIds(
                aryEq(new UUID[] {MASTER_ID}), eq(DATE), eq(to))).thenReturn(List.of());
        MasterScheduleService service = spyService();

        Map<UUID, int[]> probe = service.reduceEffectiveRangeBatch(
                List.of(MASTER_ID), DATE, DATE.plusDays(HORIZON_DAYS - 1),
                (masterId, days) -> {
                    SpanBoundedDays bounded = (SpanBoundedDays) days;
                    return new int[] {bounded.longestPossibleSpan().isZero() ? 1 : 0, bounded.firstScheduledIndex()};
                });

        assertThat(probe.get(MASTER_ID)).containsExactly(1, HORIZON_DAYS);
        verify(scheduleMapper, times(0)).toEffectiveDay(any(), any(), anyList());
    }

    /**
     * The other half of the same claim: a reducer that walks EVERY day still sees the whole range,
     * in order, with one fold per date — laziness is a materialisation strategy, never a truncated
     * search. {@link MasterScheduleService#resolveEffectiveRangeBatch} is exactly that reducer, which
     * is why its long-standing contract is unchanged.
     */
    @Test
    @DisplayName("should_foldEveryDayExactlyOnce_when_theReducerReadsTheWholeRange")
    void should_foldEveryDayExactlyOnce_when_theReducerReadsTheWholeRange() {
        MasterScheduleService service = stubbedHorizon();

        Map<UUID, List<EffectiveDayResponse>> days = service.resolveEffectiveRangeBatch(
                List.of(MASTER_ID), DATE, DATE.plusDays(HORIZON_DAYS - 1));

        assertThat(days.get(MASTER_ID)).hasSize(HORIZON_DAYS);
        assertThat(days.get(MASTER_ID))
                .extracting(EffectiveDayResponse::date)
                .containsExactlyElementsOf(horizon());
        verify(scheduleMapper, times(HORIZON_DAYS)).toEffectiveDay(any(), any(), anyList());
    }

    /**
     * A second walk of the same master's list — the gate does one per distinct effective duration —
     * must re-READ the folded days, never re-FOLD them. Without the memo, two durations would double
     * the fold cost the bound exists to remove.
     */
    @Test
    @DisplayName("should_memoiseFoldedDays_when_theReducerWalksTheListTwice")
    void should_memoiseFoldedDays_when_theReducerWalksTheListTwice() {
        MasterScheduleService service = stubbedHorizon();

        service.reduceEffectiveRangeBatch(List.of(MASTER_ID), DATE, DATE.plusDays(HORIZON_DAYS - 1),
                (masterId, days) -> days.get(0).date().equals(days.get(0).date()));

        verify(scheduleMapper, times(1)).toEffectiveDay(any(), any(), anyList());
    }

    /**
     * The view's escape contract used to be javadoc-only. A reducer that returned {@code days}
     * itself handed the caller a list whose already-folded prefix reads fine and whose unfolded tail
     * dereferences detached proxies once the transaction closes — a {@code
     * LazyInitializationException} at an arbitrary, data-dependent index, far from the reducer that
     * caused it. This pins the 2026-09-15 enforcement: the view is marked SPENT the moment its
     * reducer returns, so the very first post-return read fails loudly and deterministically, naming
     * the rule it broke.
     *
     * <p>Index 0 is deliberately read INSIDE the reducer first, so the day it asks for afterwards is
     * already memoised: the guard is about the contract, not about whether that particular element
     * happens to be cached — otherwise the failure would still be data-dependent.
     */
    @Test
    @DisplayName("should_throwIllegalState_when_aReducerStoresTheViewAndReadsItAfterReturning")
    void should_throwIllegalState_when_aReducerStoresTheViewAndReadsItAfterReturning() {
        MasterScheduleService service = stubbedHorizon();
        List<List<EffectiveDayResponse>> escaped = new ArrayList<>();

        Map<UUID, LocalDate> insideTheReducer = service.reduceEffectiveRangeBatch(
                List.of(MASTER_ID), DATE, DATE.plusDays(HORIZON_DAYS - 1),
                (masterId, days) -> {
                    escaped.add(days);
                    return days.get(0).date();
                });

        assertThat(insideTheReducer)
                .as("premise: the same read was legal INSIDE the reducer, so the throw below is "
                        + "about escape, not about a broken view")
                .containsExactly(Map.entry(MASTER_ID, DATE));
        assertThat(escaped.get(0))
                .as("size() folds nothing and therefore stays legal after the view is spent")
                .hasSize(HORIZON_DAYS);
        assertThatThrownBy(() -> escaped.get(0).get(0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SPENT")
                .hasMessageContaining("List.copyOf");
    }

    /**
     * The other side of the same flag: {@link MasterScheduleService#resolveEffectiveRangeBatch} IS a
     * reducer that forces the whole view ({@code List.copyOf(days)}) from inside the callback, so the
     * flag must flip AFTER the reducer returns, never during. A day read back off the returned copy —
     * i.e. after the view was spent — must still be the folded value.
     */
    @Test
    @DisplayName("should_stillMaterialiseEveryDay_when_theReducerCopiesTheViewBeforeReturning")
    void should_stillMaterialiseEveryDay_when_theReducerCopiesTheViewBeforeReturning() {
        MasterScheduleService service = stubbedHorizon();

        Map<UUID, List<EffectiveDayResponse>> days = service.resolveEffectiveRangeBatch(
                List.of(MASTER_ID), DATE, DATE.plusDays(HORIZON_DAYS - 1));

        assertThat(days.get(MASTER_ID)).hasSize(HORIZON_DAYS);
        assertThat(days.get(MASTER_ID).get(HORIZON_DAYS - 1).date())
                .isEqualTo(DATE.plusDays(HORIZON_DAYS - 1));
    }

    /** {@code BookingWindow.MAX_DAYS_AHEAD + 1} — the window the batched gate folds over. */
    private static final int HORIZON_DAYS = 181;

    private List<LocalDate> horizon() {
        return IntStream.range(0, HORIZON_DAYS).mapToObj(DATE::plusDays).toList();
    }

    // ---- B582: weekly-template error codes (weekly path only) ----

    private static final UUID ACTOR_ID = UUID.randomUUID();

    private com.beautica.master.entity.Master activeMaster() {
        com.beautica.master.entity.Master master = org.mockito.Mockito.mock(com.beautica.master.entity.Master.class);
        when(master.isActive()).thenReturn(true);
        when(masterRepository.findByIdWithUserAndSalon(MASTER_ID)).thenReturn(java.util.Optional.of(master));
        return master;
    }

    private static WorkIntervalDto interval(int fromHour, int toHour) {
        return new WorkIntervalDto(LocalTime.of(fromHour, 0), LocalTime.of(toHour, 0));
    }

    private static com.beautica.master.dto.WeeklyScheduleRequest weekly(
            LocalDate from, LocalDate to, com.beautica.master.dto.WeeklyScheduleDayRequest... days) {
        return new com.beautica.master.dto.WeeklyScheduleRequest(from, to, List.of(days));
    }

    private static void assertCode(Throwable thrown, com.beautica.common.exception.ScheduleErrorCode code) {
        assertThat(thrown).isInstanceOfSatisfying(com.beautica.common.exception.ScheduleValidationException.class,
                ex -> assertThat(ex.getCode()).isEqualTo(code));
    }

    @Test
    @DisplayName("should_useCodedBoundsCheck_when_upsertWeeklySchedule")
    void should_useCodedBoundsCheck_when_upsertWeeklySchedule() {
        activeMaster();
        MasterScheduleService service = spyService();
        var failure = new com.beautica.common.exception.ScheduleValidationException(
                com.beautica.common.exception.ScheduleErrorCode.SCHEDULE_RANGE_START_PAST);
        org.mockito.Mockito.doThrow(failure).when(dateMath).assertWithinBoundsCoded(DATE, DATE.plusDays(7));

        assertThatThrownBy(() -> service.upsertWeeklySchedule(
                ACTOR_ID, MASTER_ID, null, weekly(DATE, DATE.plusDays(7))))
                .isSameAs(failure);
        verify(dateMath, org.mockito.Mockito.never()).assertWithinBounds(any(), any());
    }

    @Test
    @DisplayName("should_throwWindowOverlapCode_when_windowOverlapsAnotherSchedule")
    void should_throwWindowOverlapCode_when_windowOverlapsAnotherSchedule() {
        activeMaster();
        var existing = org.mockito.Mockito.mock(com.beautica.master.entity.WeeklySchedule.class);
        when(existing.getValidFrom()).thenReturn(DATE);
        when(existing.getValidTo()).thenReturn(DATE.plusDays(30));
        when(weeklyScheduleRepository.findByMasterIdForUpdate(MASTER_ID)).thenReturn(List.of(existing));
        MasterScheduleService service = spyService();

        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(() -> service.upsertWeeklySchedule(
                ACTOR_ID, MASTER_ID, null, weekly(DATE.plusDays(10), DATE.plusDays(20))));

        assertCode(thrown, com.beautica.common.exception.ScheduleErrorCode.SCHEDULE_WINDOW_OVERLAP);
        assertThat(thrown).hasMessage("Invalid weekly schedule");
    }

    @Test
    @DisplayName("should_throwDayInvalidCode_when_dayIntervalsOverlap")
    void should_throwDayInvalidCode_when_dayIntervalsOverlap() {
        activeMaster();
        when(dateMath.cap()).thenReturn(DATE.plusYears(2));
        MasterScheduleService service = spyService();
        var day = new com.beautica.master.dto.WeeklyScheduleDayRequest(1, List.of(interval(9, 13), interval(12, 17)));

        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(() -> service.upsertWeeklySchedule(
                ACTOR_ID, MASTER_ID, null, weekly(DATE, null, day)));

        assertCode(thrown, com.beautica.common.exception.ScheduleErrorCode.SCHEDULE_DAY_INVALID);
    }

    @Test
    @DisplayName("should_throwDayInvalidCode_when_explicitTimesDayHasNoTimes")
    void should_throwDayInvalidCode_when_explicitTimesDayHasNoTimes() {
        activeMaster();
        when(dateMath.cap()).thenReturn(DATE.plusYears(2));
        MasterScheduleService service = spyService();
        var day = new com.beautica.master.dto.WeeklyScheduleDayRequest(
                1, com.beautica.master.entity.WeekdayMode.EXPLICIT_TIMES, List.of(), List.of());

        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(() -> service.upsertWeeklySchedule(
                ACTOR_ID, MASTER_ID, null, weekly(DATE, null, day)));

        assertCode(thrown, com.beautica.common.exception.ScheduleErrorCode.SCHEDULE_DAY_INVALID);
    }

    @Test
    @DisplayName("should_keepPlainBusinessException_when_overrideIntervalsOverlap")
    void should_keepPlainBusinessException_when_overrideIntervalsOverlap() {
        activeMaster();
        when(dateMath.isEditable(DATE)).thenReturn(true);
        MasterScheduleService service = spyService();
        var request = new com.beautica.master.dto.ScheduleOverrideRequest(DATE,
                com.beautica.master.entity.ScheduleExceptionKind.CUSTOM_HOURS, null,
                List.of(interval(9, 13), interval(12, 17)), null, false, null, null, false);

        assertThatThrownBy(() -> service.upsertOverride(ACTOR_ID, MASTER_ID, request))
                .isExactlyInstanceOf(com.beautica.common.exception.BusinessException.class)
                .hasMessage("Intervals within a day must not overlap");
    }

    /**
     * A master with NO override and NO template over the whole horizon: every date resolves through
     * {@code resolveFromTemplate(date, null)} to a single {@code NO_SCHEDULE} day, so the number of
     * {@code toEffectiveDay} calls IS the number of days folded — the quantity these tests bound.
     */
    private MasterScheduleService stubbedHorizon() {
        LocalDate to = DATE.plusDays(HORIZON_DAYS - 1);
        when(dateMath.expandInclusive(DATE, to, ScheduleDateMath.MAX_EXPANSION_SPAN_DAYS)).thenReturn(horizon());
        when(scheduleExceptionRepository.findByMasterIdsAndDateBetweenWithIntervals(
                List.of(MASTER_ID), DATE, to)).thenReturn(List.of());
        when(weeklyScheduleRepository.findTemplateIntervalRowsByMasterIds(
                aryEq(new UUID[] {MASTER_ID}), eq(DATE), eq(to))).thenReturn(List.of());
        when(scheduleMapper.toEffectiveDay(any(), any(), anyList()))
                .thenAnswer(invocation -> new EffectiveDayResponse(
                        invocation.getArgument(0), invocation.getArgument(1), List.of()));
        return spyService();
    }

    // ---- Phase 581 (SCH-D12): template save replaces overrides in [max(validFrom, today), effectiveTo] ----

    private Master arrangeTemplateSave(MasterScheduleService service, LocalDate today, LocalDate cap) {
        Master master = org.mockito.Mockito.mock(Master.class);
        when(master.isActive()).thenReturn(true);
        when(masterRepository.findByIdWithUserAndSalon(MASTER_ID)).thenReturn(java.util.Optional.of(master));
        org.mockito.Mockito.lenient().when(dateMath.today()).thenReturn(today);
        org.mockito.Mockito.lenient().when(dateMath.cap()).thenReturn(cap);
        org.mockito.Mockito.lenient().when(weeklyScheduleRepository.save(any()))
                .thenAnswer(inv -> inv.getArgument(0));
        org.mockito.Mockito.lenient().doNothing().when(service).evictSlotsAfterCommit(any());
        return master;
    }

    @Test
    @DisplayName("should_deleteExactCandidateDates_when_firstCreateStartsInFuture")
    void should_deleteExactCandidateDates_when_firstCreateStartsInFuture() {
        MasterScheduleService service = spyService();
        LocalDate today = LocalDate.of(2026, 12, 2);
        LocalDate validFrom = today.plusDays(3);
        LocalDate validTo = today.plusDays(30);
        arrangeTemplateSave(service, today, today.plusYears(2));
        Runnable lock = org.mockito.Mockito.mock(Runnable.class);
        List<LocalDate> candidates = List.of(validFrom, validFrom.plusDays(4), validTo);
        when(scheduleExceptionRepository.findDatesByMasterIdAndDateBetween(MASTER_ID, validFrom, validTo))
                .thenReturn(candidates);

        service.upsertWeeklySchedule(MASTER_ID, MASTER_ID, null,
                new WeeklyScheduleRequest(validFrom, validTo, List.of()), lock);

        verify(lock).run();
        verify(scheduleExceptionRepository).findDatesByMasterIdAndDateBetween(MASTER_ID, validFrom, validTo);
        verify(scheduleExceptionRepository).deleteByMasterIdAndDateIn(MASTER_ID, candidates);
    }

    @Test
    @DisplayName("should_clampRangeStartToToday_when_validFromIsInThePast")
    void should_clampRangeStartToToday_when_validFromIsInThePast() {
        MasterScheduleService service = spyService();
        LocalDate today = LocalDate.of(2026, 12, 2);
        LocalDate validTo = today.plusDays(10);
        arrangeTemplateSave(service, today, today.plusYears(2));
        when(scheduleExceptionRepository.findDatesByMasterIdAndDateBetween(MASTER_ID, today, validTo))
                .thenReturn(List.of(today));

        service.upsertWeeklySchedule(MASTER_ID, MASTER_ID, null,
                new WeeklyScheduleRequest(today.minusDays(5), validTo, List.of()));

        verify(scheduleExceptionRepository).findDatesByMasterIdAndDateBetween(MASTER_ID, today, validTo);
        verify(scheduleExceptionRepository).deleteByMasterIdAndDateIn(MASTER_ID, List.of(today));
    }

    @Test
    @DisplayName("should_useFarFutureCapAsRangeEnd_when_templateIsOpenEnded")
    void should_useFarFutureCapAsRangeEnd_when_templateIsOpenEnded() {
        MasterScheduleService service = spyService();
        LocalDate today = LocalDate.of(2026, 12, 2);
        LocalDate cap = today.plusYears(2);
        arrangeTemplateSave(service, today, cap);

        service.upsertWeeklySchedule(MASTER_ID, MASTER_ID, null,
                new WeeklyScheduleRequest(today, null, List.of()));

        verify(scheduleExceptionRepository).findDatesByMasterIdAndDateBetween(MASTER_ID, today, cap);
    }

    @Test
    @DisplayName("should_notDeleteButStillEvict_when_noCandidateDateQualifies")
    void should_notDeleteButStillEvict_when_noCandidateDateQualifies() {
        MasterScheduleService service = spyService();
        LocalDate today = LocalDate.of(2026, 12, 2);
        Master master = arrangeTemplateSave(service, today, today.plusYears(2));
        org.mockito.Mockito.lenient().when(master.getId()).thenReturn(MASTER_ID);
        UUID scheduleId = UUID.randomUUID();
        LocalDate validTo = today.plusDays(30);
        WeeklySchedule existing = WeeklySchedule.builder().master(master).validFrom(today).validTo(validTo)
                .intervals(new java.util.ArrayList<>()).build();
        when(weeklyScheduleRepository.findByIdWithIntervals(scheduleId)).thenReturn(java.util.Optional.of(existing));
        when(scheduleExceptionRepository.findDatesByMasterIdAndDateBetween(MASTER_ID, today, validTo))
                .thenReturn(List.of(today.plusDays(1), today.plusDays(8)));

        service.upsertWeeklySchedule(MASTER_ID, MASTER_ID, scheduleId,
                new WeeklyScheduleRequest(today, validTo, List.of()));

        verify(scheduleExceptionRepository, org.mockito.Mockito.never()).deleteByMasterIdAndDateIn(any(), any());
        verify(service).evictSlotsAfterCommit(master);
    }

    @Test
    @DisplayName("should_throwNotFoundWithoutRepositoryDelete_when_scheduleIdIsForeign")
    void should_throwNotFoundWithoutRepositoryDelete_when_scheduleIdIsForeign() {
        MasterScheduleService service = spyService();
        LocalDate today = LocalDate.of(2026, 12, 2);
        arrangeTemplateSave(service, today, today.plusYears(2));
        UUID scheduleId = UUID.randomUUID();
        when(weeklyScheduleRepository.findByIdWithIntervals(scheduleId)).thenReturn(java.util.Optional.empty());
        var request = new WeeklyScheduleRequest(today, today.plusDays(10), List.of());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.upsertWeeklySchedule(MASTER_ID, MASTER_ID, scheduleId, request))
                .isInstanceOf(com.beautica.common.exception.NotFoundException.class);

        verify(scheduleExceptionRepository, org.mockito.Mockito.never())
                .findDatesByMasterIdAndDateBetween(any(), any(), any());
        verify(scheduleExceptionRepository, org.mockito.Mockito.never()).deleteByMasterIdAndDateIn(any(), any());
    }

    @Test
    @DisplayName("should_throwNotFoundAndNeverQueryOrDelete_when_scheduleBelongsToDifferentMaster")
    void should_throwNotFoundAndNeverQueryOrDelete_when_scheduleBelongsToDifferentMaster() {
        MasterScheduleService service = spyService();
        LocalDate today = LocalDate.of(2026, 12, 2);
        Master master = arrangeTemplateSave(service, today, today.plusYears(2));
        org.mockito.Mockito.lenient().when(master.getId()).thenReturn(MASTER_ID);
        Master otherMaster = org.mockito.Mockito.mock(Master.class);
        when(otherMaster.getId()).thenReturn(UUID.randomUUID());
        UUID scheduleId = UUID.randomUUID();
        WeeklySchedule foreign = WeeklySchedule.builder().master(otherMaster).validFrom(today)
                .validTo(today.plusDays(30)).intervals(new java.util.ArrayList<>()).build();
        when(weeklyScheduleRepository.findByIdWithIntervals(scheduleId)).thenReturn(java.util.Optional.of(foreign));
        var request = new WeeklyScheduleRequest(today, today.plusDays(10), List.of());

        assertThatThrownBy(() -> service.upsertWeeklySchedule(MASTER_ID, MASTER_ID, scheduleId, request))
                .isInstanceOf(com.beautica.common.exception.NotFoundException.class)
                .hasMessage("Schedule not found");

        verify(weeklyScheduleRepository, org.mockito.Mockito.never()).save(any());
        verify(scheduleExceptionRepository, org.mockito.Mockito.never())
                .findDatesByMasterIdAndDateBetween(any(), any(), any());
        verify(scheduleExceptionRepository, org.mockito.Mockito.never()).deleteByMasterIdAndDateIn(any(), any());
        assertThat(foreign.getValidTo()).as("foreign schedule not mutated, actual=%s", foreign.getValidTo())
                .isEqualTo(today.plusDays(30));
    }

    @Test
    @DisplayName("should_notLockOrDelete_when_actorForbidden")
    void should_notLockOrDelete_when_actorForbidden() {
        MasterScheduleService service = spyService();
        LocalDate today = LocalDate.of(2026, 12, 2);
        Master master = arrangeTemplateSave(service, today, today.plusYears(2));
        org.mockito.Mockito.doThrow(new com.beautica.common.exception.ForbiddenException("no"))
                .when(authz).enforceCanManageMasterSchedule(MASTER_ID, master);
        Runnable lock = org.mockito.Mockito.mock(Runnable.class);
        var request = new WeeklyScheduleRequest(today, today.plusDays(10), List.of());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.upsertWeeklySchedule(MASTER_ID, MASTER_ID, null, request, lock))
                .isInstanceOf(com.beautica.common.exception.ForbiddenException.class);

        verify(lock, org.mockito.Mockito.never()).run();
        verify(scheduleExceptionRepository, org.mockito.Mockito.never()).deleteByMasterIdAndDateIn(any(), any());
    }

    @Test
    @DisplayName("should_notDelete_when_windowOverlaps")
    void should_notDelete_when_windowOverlaps() {
        MasterScheduleService service = spyService();
        LocalDate today = LocalDate.of(2026, 12, 2);
        arrangeTemplateSave(service, today, today.plusYears(2));
        WeeklySchedule existing = org.mockito.Mockito.mock(WeeklySchedule.class);
        when(existing.getValidFrom()).thenReturn(today);
        when(existing.getValidTo()).thenReturn(today.plusDays(20));
        when(weeklyScheduleRepository.findByMasterIdForUpdate(MASTER_ID)).thenReturn(List.of(existing));
        var request = new WeeklyScheduleRequest(today.plusDays(5), today.plusDays(10), List.of());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.upsertWeeklySchedule(MASTER_ID, MASTER_ID, null, request))
                .isInstanceOf(com.beautica.common.exception.BusinessException.class);

        verify(scheduleExceptionRepository, org.mockito.Mockito.never()).deleteByMasterIdAndDateIn(any(), any());
    }
}
