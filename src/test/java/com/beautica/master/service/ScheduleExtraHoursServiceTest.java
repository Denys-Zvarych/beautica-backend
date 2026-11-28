package com.beautica.master.service;

import com.beautica.common.cache.MasterCachePrefixEvictor;
import com.beautica.common.cache.MasterProfileCacheEvictor;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ExtraModeMismatchException;
import com.beautica.common.security.AuthorizationService;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.EffectiveDaySource;
import com.beautica.master.dto.ExtraHoursDto;
import com.beautica.master.dto.ExtraHoursRequest;
import com.beautica.master.dto.ExtraHoursResponse;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.ScheduleExtraHours;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.master.repository.MasterRepository;
import com.beautica.master.repository.ScheduleExceptionRepository;
import com.beautica.master.repository.ScheduleExtraHoursRepository;
import com.beautica.master.repository.WeeklyScheduleRepository;
import com.beautica.master.service.ScheduleExtraHoursService.ExtraHoursChange;
import com.beautica.service.service.SalonCatalogCacheEvictor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ScheduleExtraHoursService — /add semantics, validation, caps, replace/delete primitives")
class ScheduleExtraHoursServiceTest {

    private static final UUID ACTOR = UUID.randomUUID();
    private static final UUID MASTER_ID = UUID.randomUUID();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2027-03-01T10:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate DATE = LocalDate.of(2027, 3, 10);

    private ScheduleExtraHoursRepository repository;
    private MasterScheduleService scheduleService;
    private ScheduleExtraHoursService service;
    private Master master;
    private MasterSearchVisibilityGuard searchGuard;

    @BeforeEach
    void setUp() {
        repository = mock(ScheduleExtraHoursRepository.class);
        ScheduleDateMath dateMath = new ScheduleDateMath(CLOCK);
        ScheduleMapper mapper = new ScheduleMapper();
        scheduleService = spy(new MasterScheduleService(
                mock(WeeklyScheduleRepository.class), mock(ScheduleExceptionRepository.class),
                mock(MasterRepository.class), dateMath, mock(AuthorizationService.class), mapper,
                mock(MasterCachePrefixEvictor.class), mock(MasterProfileCacheEvictor.class),
                mock(SalonCatalogCacheEvictor.class), mock(MasterSearchVisibilityGuard.class),
                mock(ScheduleExtraHoursRepository.class)));
        master = mock(Master.class);
        when(master.getId()).thenReturn(MASTER_ID);
        searchGuard = mock(MasterSearchVisibilityGuard.class);
        doReturn(master).when(scheduleService).requireScheduleManagementAuthority(ACTOR, MASTER_ID);
        doNothing().when(scheduleService).evictSlotsAfterCommit(any());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        service = new ScheduleExtraHoursService(repository, scheduleService, dateMath, mapper, searchGuard);
    }

    private static WorkIntervalDto w(int fromH, int fromM, int toH, int toM) {
        return new WorkIntervalDto(LocalTime.of(fromH, fromM), LocalTime.of(toH, toM));
    }

    private void baseIs(EffectiveDaySource source, List<WorkIntervalDto> intervals, List<LocalTime> times) {
        doReturn(new EffectiveDayResponse(DATE, source, intervals, times))
                .when(scheduleService).resolveBaseDay(MASTER_ID, DATE);
    }

    private static AddExtraHoursRequest addWindows(WorkIntervalDto... windows) {
        return new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(windows), null);
    }

    private static AddExtraHoursRequest addTimes(LocalTime... times) {
        return new AddExtraHoursRequest(WeekdayMode.EXPLICIT_TIMES, null, List.of(times));
    }

    private ScheduleExtraHours storedRow(WeekdayMode mode, List<WorkIntervalDto> windows, List<LocalTime> times) {
        ScheduleExtraHours row = ScheduleExtraHours.of(master, DATE, ACTOR);
        row.changeMode(mode);
        windows.forEach(window -> row.addInterval(window.startTime(), window.endTime()));
        times.forEach(row::addTime);
        when(repository.findByMasterIdAndDate(MASTER_ID, DATE)).thenReturn(Optional.of(row));
        return row;
    }

    private ScheduleExtraHours savedRow() {
        ArgumentCaptor<ScheduleExtraHours> captor = ArgumentCaptor.forClass(ScheduleExtraHours.class);
        verify(repository).save(captor.capture());
        return captor.getValue();
    }

    private static List<WorkIntervalDto> windowsOf(ScheduleExtraHours row) {
        return row.getIntervals().stream()
                .map(i -> new WorkIntervalDto(i.getStartTime(), i.getEndTime()))
                .sorted(java.util.Comparator.comparing(WorkIntervalDto::startTime))
                .toList();
    }

    // ---- /add ---------------------------------------------------------------------------

    @Test
    @DisplayName("should store requested window when base is no schedule")
    void should_storeRequestedWindow_when_baseIsNoSchedule() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);

        EffectiveDayResponse result = service.addExtraHours(
                ACTOR, MASTER_ID, DATE, addWindows(w(10, 0, 11, 30)));

        ScheduleExtraHours row = savedRow();
        assertThat(row.getMode()).isEqualTo(WeekdayMode.INTERVAL);
        assertThat(windowsOf(row)).containsExactly(w(10, 0, 11, 30));
        assertThat(result.availableIntervals()).containsExactly(w(10, 0, 11, 30));
        assertThat(result.source()).isEqualTo(EffectiveDaySource.NO_SCHEDULE);
        verify(scheduleService).evictSlotsAfterCommit(master);
    }

    @Test
    @DisplayName("should store requested window when base is day off override")
    void should_storeRequestedWindow_when_baseIsDayOffOverride() {
        baseIs(EffectiveDaySource.OVERRIDE_DAY_OFF, List.of(), null);

        service.addExtraHours(ACTOR, MASTER_ID, DATE, addWindows(w(10, 0, 11, 30)));

        assertThat(windowsOf(savedRow())).containsExactly(w(10, 0, 11, 30));
    }

    @Test
    @DisplayName("should store only the part outside the base when request extends the template")
    void should_storeOnlyThePartOutsideTheBase_when_requestExtendsTheTemplate() {
        baseIs(EffectiveDaySource.TEMPLATE, List.of(w(9, 0, 18, 0)), null);

        EffectiveDayResponse result = service.addExtraHours(
                ACTOR, MASTER_ID, DATE, addWindows(w(9, 0, 19, 30)));

        assertThat(windowsOf(savedRow())).containsExactly(w(18, 0, 19, 30));
        assertThat(result.intervals()).as("base fields stay the base").containsExactly(w(9, 0, 18, 0));
        assertThat(result.availableIntervals()).containsExactly(w(9, 0, 19, 30));
    }

    @Test
    @DisplayName("should store nothing and return the day when request is fully inside the base")
    void should_storeNothingAndReturnTheDay_when_requestIsFullyInsideTheBase() {
        baseIs(EffectiveDaySource.TEMPLATE, List.of(w(9, 0, 18, 0)), null);

        EffectiveDayResponse result = service.addExtraHours(
                ACTOR, MASTER_ID, DATE, addWindows(w(10, 0, 12, 0)));

        verify(repository, never()).save(any());
        assertThat(result.extra()).isNull();
        assertThat(result.intervals()).containsExactly(w(9, 0, 18, 0));
    }

    @Test
    @DisplayName("should merge into one window when second add touches the stored extras")
    void should_mergeIntoOneWindow_when_secondAddTouchesTheStoredExtras() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);
        ScheduleExtraHours row = storedRow(WeekdayMode.INTERVAL, List.of(w(10, 0, 11, 30)), List.of());

        service.addExtraHours(ACTOR, MASTER_ID, DATE, addWindows(w(11, 30, 12, 0)));

        assertThat(windowsOf(row)).containsExactly(w(10, 0, 12, 0));
    }

    @Test
    @DisplayName("should store only new times when explicit request overlaps explicit base")
    void should_storeOnlyNewTimes_when_explicitRequestOverlapsExplicitBase() {
        baseIs(EffectiveDaySource.TEMPLATE, List.of(w(10, 0, 12, 0)), List.of(LocalTime.of(10, 0), LocalTime.of(12, 0)));

        service.addExtraHours(ACTOR, MASTER_ID, DATE, addTimes(LocalTime.of(12, 0), LocalTime.of(15, 0)));

        ScheduleExtraHours row = savedRow();
        assertThat(row.getMode()).isEqualTo(WeekdayMode.EXPLICIT_TIMES);
        assertThat(row.getTimes()).extracting(t -> t.getSlotTime()).containsExactly(LocalTime.of(15, 0));
    }

    @Test
    @DisplayName("should accept either mode when base is not working")
    void should_acceptEitherMode_when_baseIsNotWorking() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);

        service.addExtraHours(ACTOR, MASTER_ID, DATE, addTimes(LocalTime.of(10, 0)));

        assertThat(savedRow().getMode()).isEqualTo(WeekdayMode.EXPLICIT_TIMES);
    }

    @Test
    @DisplayName("should reject mode mismatch when base is a working interval day and request is explicit")
    void should_rejectModeMismatch_when_baseIsAWorkingIntervalDayAndRequestIsExplicit() {
        baseIs(EffectiveDaySource.TEMPLATE, List.of(w(9, 0, 18, 0)), null);

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, DATE, addTimes(LocalTime.of(19, 0))))
                .isInstanceOf(ExtraModeMismatchException.class);
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("should reject mode mismatch when base is a working explicit day and request is interval")
    void should_rejectModeMismatch_when_baseIsAWorkingExplicitDayAndRequestIsInterval() {
        baseIs(EffectiveDaySource.OVERRIDE_CUSTOM, List.of(w(10, 0, 12, 0)),
                List.of(LocalTime.of(10, 0), LocalTime.of(12, 0)));

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, DATE, addWindows(w(18, 0, 19, 0))))
                .isInstanceOf(ExtraModeMismatchException.class);
    }

    @Test
    @DisplayName("should reject mode mismatch when stored extras have the other mode")
    void should_rejectModeMismatch_when_storedExtrasHaveTheOtherMode() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);
        storedRow(WeekdayMode.EXPLICIT_TIMES, List.of(), List.of(LocalTime.of(10, 0)));

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, DATE, addWindows(w(14, 0, 15, 0))))
                .isInstanceOf(ExtraModeMismatchException.class);
    }

    // ---- caps on the merged day ---------------------------------------------------------

    private static List<WorkIntervalDto> sixDisjointWindows() {
        List<WorkIntervalDto> windows = new ArrayList<>();
        for (int hour = 6; hour < 18; hour += 2) {
            windows.add(w(hour, 0, hour + 1, 0));
        }
        return windows;
    }

    @Test
    @DisplayName("should reject add when merged day would exceed six windows")
    void should_rejectAdd_when_mergedDayWouldExceedSixWindows() {
        baseIs(EffectiveDaySource.TEMPLATE, sixDisjointWindows(), null);

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, DATE, addWindows(w(20, 0, 21, 0))))
                .isInstanceOf(BusinessException.class);
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("should accept add when extra merges into a base window so count stays at six")
    void should_acceptAdd_when_extraMergesIntoABaseWindowSoCountStaysAtSix() {
        baseIs(EffectiveDaySource.TEMPLATE, sixDisjointWindows(), null);

        EffectiveDayResponse result = service.addExtraHours(ACTOR, MASTER_ID, DATE, addWindows(w(16, 0, 17, 30)));

        assertThat(result.availableIntervals()).hasSize(6);
        assertThat(windowsOf(savedRow())).containsExactly(w(17, 0, 17, 30));
    }

    @Test
    @DisplayName("should reject add when merged day would exceed twenty four times")
    void should_rejectAdd_when_mergedDayWouldExceedTwentyFourTimes() {
        List<LocalTime> twentyFour = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            twentyFour.add(LocalTime.of(i, 0));
        }
        baseIs(EffectiveDaySource.TEMPLATE, List.of(w(0, 0, 23, 0)), twentyFour);

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, DATE, addTimes(LocalTime.of(5, 30))))
                .isInstanceOf(BusinessException.class);
        verify(repository, never()).save(any());
    }

    // ---- request validation -------------------------------------------------------------

    @Test
    @DisplayName("should reject past date when adding")
    void should_rejectPastDate_when_adding() {
        LocalDate yesterday = LocalDate.of(2027, 2, 28);

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, yesterday, addWindows(w(10, 0, 11, 0))))
                .isInstanceOf(BusinessException.class);
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("should reject date beyond two years when adding")
    void should_rejectDateBeyondTwoYears_when_adding() {
        LocalDate far = LocalDate.of(2029, 3, 2);

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, far, addWindows(w(10, 0, 11, 0))))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("should reject window when it runs past the end of the day")
    void should_rejectWindow_when_itRunsPastTheEndOfTheDay() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, DATE,
                addWindows(new WorkIntervalDto(LocalTime.of(23, 0), LocalTime.of(23, 59, 30)))))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("should reject window when end is not after start")
    void should_rejectWindow_when_endIsNotAfterStart() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, DATE, addWindows(w(18, 0, 10, 0))))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("should reject window when shorter than fifteen minutes")
    void should_rejectWindow_when_shorterThanFifteenMinutes() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, DATE, addWindows(w(10, 0, 10, 10))))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("should reject window when not on a five minute boundary")
    void should_rejectWindow_when_notOnAFiveMinuteBoundary() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, DATE, addWindows(w(10, 3, 11, 0))))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("should reject time when not on a five minute boundary")
    void should_rejectTime_when_notOnAFiveMinuteBoundary() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);

        assertThatThrownBy(() -> service.addExtraHours(ACTOR, MASTER_ID, DATE, addTimes(LocalTime.of(10, 7))))
                .isInstanceOf(BusinessException.class);
    }

    // ---- replace / plan / delete --------------------------------------------------------

    private ExtraHoursResponse replace(WeekdayMode mode, List<WorkIntervalDto> windows, List<LocalTime> times) {
        ScheduleExtraHoursService.ReplacePlan plan = service.planReplace(MASTER_ID, DATE, mode, windows, times);
        return service.replaceExtraHours(master, ACTOR, DATE, plan);
    }

    @Test
    @DisplayName("should store exactly what is given when replacing even inside the base")
    void should_storeExactlyWhatIsGiven_when_replacingEvenInsideTheBase() {
        baseIs(EffectiveDaySource.TEMPLATE, List.of(w(9, 0, 18, 0)), null);

        ExtraHoursResponse response = replace(WeekdayMode.INTERVAL,
                List.of(w(10, 0, 12, 0), w(18, 0, 19, 0)), null);

        assertThat(windowsOf(savedRow())).containsExactly(w(10, 0, 12, 0), w(18, 0, 19, 0));
        assertThat(response.intervals()).containsExactly(w(10, 0, 12, 0), w(18, 0, 19, 0));
        assertThat(response.date()).isEqualTo(DATE);
    }

    @Test
    @DisplayName("should replace stored set and mode when put switches the mode on a free day")
    void should_replaceStoredSetAndMode_when_putSwitchesTheModeOnAFreeDay() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);
        ScheduleExtraHours row = storedRow(WeekdayMode.INTERVAL, List.of(w(10, 0, 11, 0)), List.of());

        replace(WeekdayMode.EXPLICIT_TIMES, null, List.of(LocalTime.of(14, 0)));

        assertThat(row.getMode()).isEqualTo(WeekdayMode.EXPLICIT_TIMES);
        assertThat(row.getIntervals()).isEmpty();
        assertThat(row.getTimes()).hasSize(1);
    }

    @Test
    @DisplayName("should plan current versus intended when extras shrink")
    void should_planCurrentVersusIntended_when_extrasShrink() {
        baseIs(EffectiveDaySource.TEMPLATE, List.of(w(9, 0, 18, 0)), null);
        storedRow(WeekdayMode.INTERVAL, List.of(w(18, 0, 20, 0)), List.of());

        ExtraHoursChange change = service.planReplace(MASTER_ID, DATE, WeekdayMode.INTERVAL,
                List.of(w(18, 0, 19, 0)), null).change();

        assertThat(change.current().intervals()).containsExactly(w(9, 0, 20, 0));
        assertThat(change.intended().intervals()).containsExactly(w(9, 0, 19, 0));
    }

    @Test
    @DisplayName("should plan base only when removing extras")
    void should_planBaseOnly_when_removingExtras() {
        baseIs(EffectiveDaySource.TEMPLATE, List.of(w(9, 0, 18, 0)), null);
        storedRow(WeekdayMode.INTERVAL, List.of(w(18, 0, 20, 0)), List.of());

        ExtraHoursChange change = service.planChange(MASTER_ID, DATE, null);

        assertThat(change.current().intervals()).containsExactly(w(9, 0, 20, 0));
        assertThat(change.intended().intervals()).containsExactly(w(9, 0, 18, 0));
    }

    @Test
    @DisplayName("should reject mode mismatch before any conflict scan when planning a replace on a working base")
    void should_rejectModeMismatchBeforeAnyConflictScan_when_planningAReplaceOnAWorkingBase() {
        baseIs(EffectiveDaySource.TEMPLATE, List.of(w(9, 0, 18, 0)), null);

        assertThatThrownBy(() -> service.planReplace(MASTER_ID, DATE, WeekdayMode.EXPLICIT_TIMES,
                null, List.of(LocalTime.of(19, 0))))
                .isInstanceOf(ExtraModeMismatchException.class);
    }

    @Test
    @DisplayName("should delete row and evict caches when extras exist")
    void should_deleteRowAndEvictCaches_when_extrasExist() {
        ScheduleExtraHours row = storedRow(WeekdayMode.INTERVAL, List.of(w(10, 0, 11, 0)), List.of());

        boolean existed = service.deleteExtraHours(ACTOR, MASTER_ID, DATE);

        assertThat(existed).isTrue();
        verify(repository).delete(row);
        verify(scheduleService).evictSlotsAfterCommit(master);
    }

    @Test
    @DisplayName("should bracket write with search guard when adding and deleting")
    void should_bracketWriteWithSearchGuard_when_addingAndDeleting() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);
        service.addExtraHours(ACTOR, MASTER_ID, DATE, addWindows(w(10, 0, 11, 0)));
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(searchGuard, repository);
        order.verify(searchGuard).capture(List.of(MASTER_ID));
        order.verify(repository).save(any());
        order.verify(searchGuard).clearSearchCachesIfFlipped(any());

        ScheduleExtraHours row = storedRow(WeekdayMode.INTERVAL, List.of(w(10, 0, 11, 0)), List.of());
        service.deleteExtraHours(ACTOR, MASTER_ID, DATE);
        order = org.mockito.Mockito.inOrder(searchGuard, repository);
        order.verify(searchGuard).capture(List.of(MASTER_ID));
        order.verify(repository).delete(row);
        order.verify(searchGuard).clearSearchCachesIfFlipped(any());
    }

    @Test
    @DisplayName("should resolve the day once and not reload the row when adding")
    void should_resolveTheDayOnceAndNotReloadTheRow_when_adding() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);
        storedRow(WeekdayMode.INTERVAL, List.of(w(10, 0, 11, 0)), List.of());

        service.addExtraHours(ACTOR, MASTER_ID, DATE, addWindows(w(14, 0, 15, 0)));

        verify(scheduleService).resolveBaseDay(MASTER_ID, DATE);
        verify(scheduleService, never()).resolveEffectiveDay(any(), any());
        verify(repository, org.mockito.Mockito.times(1)).findByMasterIdAndDate(MASTER_ID, DATE);
    }

    @Test
    @DisplayName("should not authorize or resolve again when writing a planned replace")
    void should_notAuthorizeOrResolveAgain_when_writingAPlannedReplace() {
        baseIs(EffectiveDaySource.NO_SCHEDULE, List.of(), null);
        ScheduleExtraHoursService.ReplacePlan plan = service.planReplace(
                MASTER_ID, DATE, WeekdayMode.INTERVAL, List.of(w(10, 0, 11, 0)), null);
        org.mockito.Mockito.clearInvocations(scheduleService);

        service.replaceExtraHours(master, ACTOR, DATE, plan);

        verify(scheduleService, never()).requireScheduleManagementAuthority(any(), any());
        verify(scheduleService, never()).resolveBaseDay(any(), any());
        verify(scheduleService, never()).resolveEffectiveDay(any(), any());
    }

    @Test
    @DisplayName("should not capture or evict when removing extras inside a day off override write")
    void should_notCaptureOrEvict_when_removingExtrasInsideADayOffOverrideWrite() {
        ScheduleExtraHours row = storedRow(WeekdayMode.INTERVAL, List.of(w(10, 0, 11, 0)), List.of());

        service.deleteExtraHoursWithinOverrideWrite(MASTER_ID, DATE);

        verify(repository).delete(row);
        verify(searchGuard, never()).capture(any());
        verify(searchGuard, never()).clearSearchCachesIfFlipped(any());
        verify(scheduleService, never()).evictSlotsAfterCommit(any());
    }

    @Test
    @DisplayName("should do nothing when deleting extras that do not exist")
    void should_doNothing_when_deletingExtrasThatDoNotExist() {
        when(repository.findByMasterIdAndDate(MASTER_ID, DATE)).thenReturn(Optional.empty());

        boolean existed = service.deleteExtraHours(ACTOR, MASTER_ID, DATE);

        assertThat(existed).isFalse();
        verify(repository, never()).delete(any());
        verify(scheduleService, never()).evictSlotsAfterCommit(any());
    }

    @Test
    @DisplayName("should reject delete when date is in the past")
    void should_rejectDelete_when_dateIsInThePast() {
        assertThatThrownBy(() -> service.deleteExtraHours(ACTOR, MASTER_ID, LocalDate.of(2027, 2, 1)))
                .isInstanceOf(BusinessException.class);
        verify(repository, never()).delete(any());
    }
}
