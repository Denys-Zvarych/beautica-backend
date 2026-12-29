package com.beautica.booking.service;

import java.time.temporal.ChronoUnit;
import com.beautica.booking.repository.BookingMasterTimeRanges;
import com.beautica.TestConstants;
import com.beautica.booking.dto.AvailableSlotResponse;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.booking.repository.BookingTimeRange;
import com.beautica.common.cache.MasterCachePrefixEvictor;
import com.beautica.master.service.ScheduleDateMath;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.util.TimeSlotCalculator;
import com.beautica.common.util.TimeSlotCalculator.TimeRange;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.EffectiveDaySource;
import com.beautica.master.dto.MasterWorkingDayResponse;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.Master;
import com.beautica.master.service.MasterScheduleService;
import com.beautica.master.service.SpanBoundedDays;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.service.repository.BookableAssignmentDurationRow;
import com.beautica.service.repository.MasterServiceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("SlotCalculationService — unit")
class SlotCalculationServiceTest {

    // Fixed clock: 2026-05-07T00:00:00Z — Kyiv is UTC+3 so this is 2026-05-07T03:00 Kyiv
    private final Clock clock = Clock.fixed(Instant.parse("2026-05-07T00:00:00Z"), ZoneOffset.UTC);

    // Shared active master stub — used in every builder-constructed MasterServiceAssignment
    // to satisfy the inactive-master guard added to getAvailableSlots().
    private static final Master ACTIVE_MASTER = Master.builder().isActive(true).build();

    @Mock
    private BookingRepository bookingRepository;

    @Mock
    private MasterServiceRepository masterServiceRepository;

    @Mock
    private com.beautica.master.timeblock.repository.MasterTimeBlockRepository timeBlockRepository;

    @Mock
    private MasterScheduleService masterScheduleService;

    @Mock
    private TimeSlotCalculator timeSlotCalculator;

    @Mock
    private ScheduleDateMath dateMath;

    @Mock
    private MasterCachePrefixEvictor cacheEvictor;

    private SlotCalculationService slotCalculationService;

    @BeforeEach
    void setUp() {
        slotCalculationService = new SlotCalculationService(
                bookingRepository,
                masterServiceRepository,
                masterScheduleService,
                dateMath,
                timeSlotCalculator,
                cacheEvictor,
                clock,
                new com.beautica.config.BookingSmsProperties(),
                timeBlockRepository);
    }

    // --- helpers: build EffectiveDayResponse the resolver would return for a date ---

    private static EffectiveDayResponse templateDay(LocalDate date, LocalTime start, LocalTime end) {
        return new EffectiveDayResponse(
                date,
                EffectiveDaySource.TEMPLATE,
                List.of(new WorkIntervalDto(start, end)));
    }

    private static EffectiveDayResponse dayOff(LocalDate date) {
        return new EffectiveDayResponse(
                date,
                EffectiveDaySource.OVERRIDE_DAY_OFF,
                List.of());
    }

    private static EffectiveDayResponse noSchedule(LocalDate date) {
        return new EffectiveDayResponse(
                date,
                EffectiveDaySource.NO_SCHEDULE,
                List.of());
    }

    @Test
    @DisplayName("should return empty list when no working hours exist for the requested day")
    void should_returnEmpty_when_noWorkingHoursForRequestedDay() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        // Use today in Kyiv — 2026-05-07 (UTC+3, so midnight UTC = 03:00 Kyiv → still May 7)
        LocalDate date = LocalDate.of(2026, 5, 7);

        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(serviceDefinition)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        // masterServiceRepository is called first — stub it before the schedule resolver
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        // No weekly template covers the date → NO_SCHEDULE with empty intervals
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(noSchedule(date));

        List<AvailableSlotResponse> result =
                slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        assertThat(result).isEmpty();
        verify(timeSlotCalculator, never()).calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("should return empty list when master has a schedule exception on the requested date")
    void should_returnEmpty_when_masterHasScheduleException() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 7);

        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(serviceDefinition)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        // A per-date DAY_OFF override closes the date → empty intervals
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(dayOff(date));

        List<AvailableSlotResponse> result =
                slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        assertThat(result).isEmpty();
        verify(timeSlotCalculator, never()).calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("should throw 400 BusinessException when the requested date is in the past")
    void should_throw400_when_dateIsInThePast() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        // Clock is fixed to 2026-05-07T00:00Z → today in Kyiv (UTC+3) is 2026-05-07
        // Pass yesterday: 2026-05-06
        LocalDate yesterday = LocalDate.of(2026, 5, 6);

        assertThatThrownBy(() ->
                slotCalculationService.getAvailableSlots(masterId, yesterday, masterServiceId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("past");
    }

    @Test
    @DisplayName("should throw 400 BusinessException when the requested date is more than 180 days ahead")
    void should_throw400_when_dateMoreThan730DaysAhead() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        // Clock is fixed to 2026-05-07T00:00Z → today in Kyiv is 2026-05-07
        // today + 181 days exceeds the 730-day limit
        LocalDate tooFar = LocalDate.now(clock.withZone(ZoneId.of("Europe/Kyiv"))).plusDays(731);

        assertThatThrownBy(() ->
                slotCalculationService.getAvailableSlots(masterId, tooFar, masterServiceId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("far ahead");
    }

    @Test
    @DisplayName("should delegate to calculator when working hours exist and no schedule exception is present")
    void should_delegateToCalculator_when_workingHoursExistAndNoException() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 7);

        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(serviceDefinition)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        // One available slot returned by the calculator
        Instant slotStart = date.atTime(LocalTime.of(10, 0))
                .atZone(ZoneId.of("Europe/Kyiv")).toInstant();
        Instant slotEnd = slotStart.plus(Duration.ofMinutes(60));
        List<TimeRange> calculatorResult = List.of(new TimeRange(slotStart, slotEnd));

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        // TEMPLATE day 09:00–17:00, no override → equivalent to the legacy working-hours window
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(templateDay(date, LocalTime.of(9, 0), LocalTime.of(17, 0)));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(OffsetDateTime.class), any(OffsetDateTime.class)))
                .thenReturn(List.of());
        when(timeSlotCalculator.calculateAvailableSlots(
                eq(date),
                eq(LocalTime.of(9, 0)),
                eq(LocalTime.of(17, 0)),
                eq(Duration.ofMinutes(60)),
                eq(Duration.ofMinutes(30)),
                eq(List.of()),
                any()))
                .thenReturn(calculatorResult);

        List<AvailableSlotResponse> result =
                slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        assertThat(result).hasSize(1);
        verify(timeSlotCalculator).calculateAvailableSlots(
                eq(date),
                eq(LocalTime.of(9, 0)),
                eq(LocalTime.of(17, 0)),
                eq(Duration.ofMinutes(60)),
                eq(Duration.ofMinutes(30)),
                eq(List.of()),
                any());
    }

    @Test
    @DisplayName("should use the master service duration override when one is set, ignoring the base duration")
    void should_useOverrideDuration_when_masterServiceHasDurationOverride() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 7);

        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        // Override duration = 45 minutes (overrides the base 60)
        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(serviceDefinition)
                .durationOverrideMinutes(45)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        Instant slotStart = date.atTime(LocalTime.of(10, 0))
                .atZone(ZoneId.of("Europe/Kyiv")).toInstant();
        Instant slotEnd = slotStart.plus(Duration.ofMinutes(45));
        List<TimeRange> calculatorResult = List.of(new TimeRange(slotStart, slotEnd));

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(templateDay(date, LocalTime.of(9, 0), LocalTime.of(17, 0)));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(OffsetDateTime.class), any(OffsetDateTime.class)))
                .thenReturn(List.of());
        when(timeSlotCalculator.calculateAvailableSlots(
                eq(date),
                eq(LocalTime.of(9, 0)),
                eq(LocalTime.of(17, 0)),
                eq(Duration.ofMinutes(45)),
                eq(Duration.ofMinutes(30)),
                eq(List.of()),
                any()))
                .thenReturn(calculatorResult);

        List<AvailableSlotResponse> result =
                slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        assertThat(result).hasSize(1);
        // Verify that the calculator was called with the override duration (45), not the base (60)
        verify(timeSlotCalculator).calculateAvailableSlots(
                eq(date),
                eq(LocalTime.of(9, 0)),
                eq(LocalTime.of(17, 0)),
                eq(Duration.ofMinutes(45)),
                eq(Duration.ofMinutes(30)),
                eq(List.of()),
                any());
    }

    @Test
    @DisplayName("should throw 400 BusinessException when total service duration including buffer exceeds 600 minutes")
    void should_throw400_when_totalDurationExceedsMaximum() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 7);

        // durationOverrideMinutes=480, bufferMinutesAfter=121 → total=601 > 600
        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(121)
                .isActive(true)
                .build();

        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(serviceDefinition)
                .durationOverrideMinutes(480)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));

        assertThatThrownBy(() ->
                slotCalculationService.getAvailableSlots(masterId, date, masterServiceId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("exceeds maximum");

        // The duration guard fires before the schedule resolver is consulted.
        verifyNoInteractions(masterScheduleService);
        verify(timeSlotCalculator, never()).calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("should throwNotFound when masterService does not exist")
    void should_throwNotFound_when_masterServiceDoesNotExist() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        // Fixed clock → Kyiv today is 2026-05-07; tomorrow is valid
        LocalDate tomorrow = LocalDate.of(2026, 5, 8);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() ->
                slotCalculationService.getAvailableSlots(masterId, tomorrow, masterServiceId))
                .isInstanceOf(NotFoundException.class);

        verifyNoInteractions(masterScheduleService);
    }

    /**
     * Security LOW-1 — {@code GET /slots} shares {@code loadBookableAssignment} with the working-days
     * projection, so the inactive case reports 404 here too (was 400 "master service is inactive"):
     * unknown, foreign and deactivated must be indistinguishable to a caller holding a stale id.
     */
    @Test
    @DisplayName("should throw NotFound (not 400) when masterService is inactive")
    void should_throwNotFound_when_masterServiceIsInactive() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate tomorrow = LocalDate.of(2026, 5, 8);

        MasterServiceAssignment inactiveMsa = mock(MasterServiceAssignment.class);
        when(inactiveMsa.isActive()).thenReturn(false);
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(inactiveMsa));

        assertThatThrownBy(() ->
                slotCalculationService.getAvailableSlots(masterId, tomorrow, masterServiceId))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("not found");

        verifyNoInteractions(masterScheduleService);
        verifyNoInteractions(timeSlotCalculator);
    }

    @Test
    @DisplayName("should passOccupiedRangesToCalculator when existing bookings present")
    void should_passOccupiedRangesToCalculator_when_existingBookingsPresent() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 9);

        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(serviceDefinition)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        BookingTimeRange occupied = new BookingTimeRange(
                OffsetDateTime.parse("2026-05-09T09:00:00+03:00"),
                OffsetDateTime.parse("2026-05-09T10:00:00+03:00"));

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(templateDay(date, LocalTime.of(9, 0), LocalTime.of(18, 0)));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(any(), any(), any()))
                .thenReturn(List.of(occupied));
        when(timeSlotCalculator.calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TimeRange>> occupiedCaptor = ArgumentCaptor.forClass(List.class);
        verify(timeSlotCalculator).calculateAvailableSlots(
                any(), any(), any(), any(), any(), occupiedCaptor.capture(), any());

        List<TimeRange> captured = occupiedCaptor.getValue();
        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).start()).isEqualTo(Instant.parse("2026-05-09T06:00:00Z"));
        assertThat(captured.get(0).end()).isEqualTo(Instant.parse("2026-05-09T07:00:00Z"));
    }

    @Test
    @DisplayName("should include buffer in total duration when service has non-zero buffer")
    void should_includeBufferInTotalDuration_when_serviceHasNonZeroBuffer() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        // Clock is fixed to 2026-05-07T00:00Z → today in Kyiv is 2026-05-07; May 8 is tomorrow (valid)
        LocalDate date = LocalDate.of(2026, 5, 8);

        ServiceDefinition serviceDefinition = mock(ServiceDefinition.class);
        when(serviceDefinition.getBaseDurationMinutes()).thenReturn(60);
        when(serviceDefinition.getBufferMinutesAfter()).thenReturn(30);
        // ServiceBookability: an active assignment must also point at an active definition.
        when(serviceDefinition.isActive()).thenReturn(true);

        MasterServiceAssignment msa = mock(MasterServiceAssignment.class);
        when(msa.isActive()).thenReturn(true);
        when(msa.getMaster()).thenReturn(ACTIVE_MASTER);
        when(msa.getDurationOverrideMinutes()).thenReturn(null);
        when(msa.getServiceDefinition()).thenReturn(serviceDefinition);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(any(), any()))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveDay(any(), any()))
                .thenReturn(templateDay(date, LocalTime.of(9, 0), LocalTime.of(18, 0)));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(any(), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        ArgumentCaptor<Duration> totalDurationCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(timeSlotCalculator).calculateAvailableSlots(
                any(), any(), any(), totalDurationCaptor.capture(), any(), any(), any());

        assertThat(totalDurationCaptor.getValue()).isEqualTo(Duration.ofMinutes(90));
    }

    @Test
    @DisplayName("should exclude slot when buffer after previous booking fills it")
    void should_excludeSlot_when_bufferAfterPreviousBookingFillsIt() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 9);

        // Service: 60 min duration + 30 min buffer = 90 min totalDuration
        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(30)
                .isActive(true)
                .build();

        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(serviceDefinition)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        // Existing booking occupies 09:00–10:00 Kyiv (06:00–07:00 UTC)
        BookingTimeRange existingBooking = new BookingTimeRange(
                OffsetDateTime.parse("2026-05-09T09:00:00+03:00"),
                OffsetDateTime.parse("2026-05-09T10:00:00+03:00"));

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(templateDay(date, LocalTime.of(9, 0), LocalTime.of(18, 0)));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(OffsetDateTime.class), any(OffsetDateTime.class)))
                .thenReturn(List.of(existingBooking));
        // Calculator returns empty — simulates the 10:00 slot being blocked because the
        // 90-min candidate window [10:00, 11:30] overlaps the occupied range [09:00, 10:00]
        when(timeSlotCalculator.calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        List<AvailableSlotResponse> result =
                slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        assertThat(result).isEmpty();

        // Confirm the calculator received totalDuration = 90 min (service 60 + buffer 30)
        ArgumentCaptor<Duration> durationCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(timeSlotCalculator).calculateAvailableSlots(
                any(), any(), any(), durationCaptor.capture(), any(), any(), any());
        assertThat(durationCaptor.getValue()).isEqualTo(Duration.ofMinutes(90));
    }

    @Test
    @DisplayName("should accept today when date is today (lower boundary)")
    void should_acceptToday_when_dateIsToday() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        // Clock fixed to 2026-05-07T00:00Z → Kyiv today is 2026-05-07
        LocalDate today = LocalDate.now(clock.withZone(ZoneId.of("Europe/Kyiv")));

        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(serviceDefinition)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveDay(any(), any()))
                .thenReturn(noSchedule(today));

        assertThatCode(() -> slotCalculationService.getAvailableSlots(masterId, today, masterServiceId))
                .as("today must be accepted as the lower boundary without throwing")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("should accept max date when date is 730 days ahead (upper boundary)")
    void should_acceptMaxDate_when_dateIs730DaysAhead() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        // Clock fixed to 2026-05-07T00:00Z → Kyiv today is 2026-05-07; today+730 is the max valid date
        LocalDate maxDate = LocalDate.now(clock.withZone(ZoneId.of("Europe/Kyiv"))).plusDays(730);

        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(serviceDefinition)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveDay(any(), any()))
                .thenReturn(noSchedule(maxDate));

        assertThatCode(() -> slotCalculationService.getAvailableSlots(masterId, maxDate, masterServiceId))
                .as("today + 180 days must be accepted as the upper boundary without throwing")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("should returnSlotsWithKyivZone when calculator returns time ranges")
    void should_returnSlotsWithKyivZone_when_calculatorReturnsTimeRanges() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 9);

        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(serviceDefinition)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        Instant slotStart = Instant.parse("2026-05-09T06:00:00Z");
        Instant slotEnd   = Instant.parse("2026-05-09T07:00:00Z");

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(templateDay(date, LocalTime.of(9, 0), LocalTime.of(18, 0)));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(any(), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new TimeRange(slotStart, slotEnd)));

        List<AvailableSlotResponse> result =
                slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        ZoneId kyiv = ZoneId.of("Europe/Kyiv");
        assertThat(result).hasSize(1);
        assertThat(result.get(0).startsAt()).isEqualTo(slotStart.atZone(kyiv));
        assertThat(result.get(0).endsAt()).isEqualTo(slotEnd.atZone(kyiv));
    }

    /**
     * Pins the exact cache-name SET a booking write sweeps. {@code available-slots} is the one that
     * closes the staleness hole (a booking of service A had been leaving service B's cached slot list
     * offering the time A consumed); the other two were already swept. Naming all three here means
     * dropping any of them from {@code BOOKING_WRITE_CACHES} fails a test rather than silently
     * re-opening a stale-availability window for the 60-second TTL.
     *
     * <p>That the sweep matches on the key's first element (the masterId) and so removes EVERY
     * service's entry is asserted end-to-end against a real Caffeine cache in
     * {@code SlotCalculationServiceCacheTest}; this unit test only owns the cache-name set.
     */
    @Test
    @DisplayName("evictMasterAvailabilityCaches — sweeps the three availability caches AND the per-master "
            + "strict verdict (master-bookable-assignments) by master prefix")
    void should_sweepAllAvailabilityCaches_when_evictMasterAvailabilityCachesCalled() {
        UUID masterId = UUID.randomUUID();

        slotCalculationService.evictMasterAvailabilityCaches(masterId);

        verify(cacheEvictor).evictByMasterPrefix(
                masterId, "available-slots", "master-service-bookable", "master-bookable-days",
                "master-bookable-assignments", "master-bookable-assignments-window");
    }

    @Test
    @DisplayName("evictMasterPeriodVerdicts — one sweep over all masters, of the period verdict only")
    void should_sweepOnlyThePeriodCache_when_evictMasterPeriodVerdictsCalled() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        slotCalculationService.evictMasterPeriodVerdicts(List.of(first, second));

        verify(cacheEvictor).evictByMasterPrefixes(Set.of(first, second), "master-bookable-assignments-window");
        verifyNoMoreInteractions(cacheEvictor);
    }

    @Test
    @DisplayName("should pass Kyiv day-boundary window to findActiveTimeRangesByMasterInRange")
    void should_passDayBoundaryWindow_when_queryingOverlappingBookings() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 7);
        ZoneId kyiv = ZoneId.of("Europe/Kyiv");

        ServiceDefinition sd = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();
        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(sd)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(templateDay(date, LocalTime.of(9, 0), LocalTime.of(17, 0)));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(any(), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        ArgumentCaptor<OffsetDateTime> startCaptor = ArgumentCaptor.forClass(OffsetDateTime.class);
        ArgumentCaptor<OffsetDateTime> endCaptor = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(bookingRepository).findActiveTimeRangesByMasterInRange(eq(masterId), startCaptor.capture(), endCaptor.capture());

        // Service must query the full day in Kyiv time: midnight-to-midnight on the target date.
        OffsetDateTime expectedStart = date.atStartOfDay(kyiv).toOffsetDateTime();
        OffsetDateTime expectedEnd = date.plusDays(1).atStartOfDay(kyiv).toOffsetDateTime();
        assertThat(startCaptor.getValue()).isEqualTo(expectedStart);
        assertThat(endCaptor.getValue()).isEqualTo(expectedEnd);
    }

    @Test
    @DisplayName("SALON_OWNER master — getAvailableSlots returns slots from working hours when no exception")
    void should_returnSlots_forOwnerMaster() {
        // Arrange — the service is master-type agnostic; an owner-master with Mon–Fri hours
        // behaves identically to any other master type in slot calculation.
        UUID masterId        = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date       = LocalDate.of(2026, 5, 7); // Thursday — working day

        ServiceDefinition sd = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(sd)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        java.time.OffsetDateTime slotStart = date.atTime(LocalTime.of(9, 0))
                .atZone(ZoneId.of("Europe/Kyiv")).toOffsetDateTime();
        java.time.OffsetDateTime slotEnd   = slotStart.plusMinutes(60);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        // TEMPLATE day 09:00–17:00, no override
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(templateDay(date, LocalTime.of(9, 0), LocalTime.of(17, 0)));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new TimeRange(slotStart.toInstant(), slotEnd.toInstant())));

        // Act
        List<AvailableSlotResponse> slots = slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        // Assert — slots returned; calculator was invoked (master-type-agnostic path taken)
        assertThat(slots).hasSize(1);
        verify(timeSlotCalculator).calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("SALON_OWNER master — schedule exception on target date returns empty slot list")
    void should_returnEmpty_forOwnerMaster_when_scheduleExceptionOnDate() {
        UUID masterId        = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date       = LocalDate.of(2026, 5, 7);

        ServiceDefinition sd = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(sd)
                .master(ACTIVE_MASTER)
                .isActive(true)
                .build();

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        // A per-date DAY_OFF override closes the date → empty intervals
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(dayOff(date));

        // Act
        List<AvailableSlotResponse> slots = slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        // Assert — exception date → empty; calculator not called
        assertThat(slots).isEmpty();
        verify(timeSlotCalculator, never()).calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any());
    }

    // ── Perf #3 — occupied bookings bucketed by civil day (end-exclusive) ──────────────────────
    //
    // hasBookableFutureSlot's entity core buckets the window's PENDING/CONFIRMED bookings by Kyiv-civil
    // date via loadOccupiedByDay, adding each booking to EVERY civil day it overlaps with an EXCLUSIVE
    // end ([dateOf(start) .. dateOf(end − ε)]). These two tests pin that bucketing directly by capturing
    // the occupied list handed to the calculator per walked day (the calculator is stubbed to return no
    // free slot, so the whole range is walked and every working day's bucket is observed).

    /** An active assignment on an active master with the given id and base duration + buffer. */
    private static MasterServiceAssignment activeAssignment(UUID masterId, int baseMinutes, int bufferMinutes) {
        Master master = Master.builder().id(masterId).isActive(true).build();
        ServiceDefinition sd = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(baseMinutes)
                .bufferMinutesAfter(bufferMinutes)
                .isActive(true)
                .build();
        return MasterServiceAssignment.builder()
                .id(UUID.randomUUID())
                .serviceDefinition(sd)
                .master(master)
                .isActive(true)
                .build();
    }

    /**
     * A booked interval as the availability path now sees it: a two-column projection
     * ({@link BookingTimeRange}), not a hydrated {@code Booking} entity (Perf MEDIUM-1).
     */
    private static BookingTimeRange bookingRange(String startIso, String endIso) {
        return new BookingTimeRange(OffsetDateTime.parse(startIso), OffsetDateTime.parse(endIso));
    }

    @Test
    @DisplayName("occupied bucketing — a booking ending exactly at midnight does NOT occupy the next civil day")
    void should_notOccupyNextDay_when_bookingEndsExactlyAtMidnight() {
        UUID masterId = UUID.randomUUID();
        LocalDate day1 = LocalDate.of(2026, 5, 10);
        LocalDate day2 = LocalDate.of(2026, 5, 11);
        MasterServiceAssignment msa = activeAssignment(masterId, 60, 0);

        // Booking [day1 22:00, day2 00:00) Kyiv — ends precisely at the day1→day2 civil midnight.
        BookingTimeRange midnightEnding = bookingRange("2026-05-10T22:00:00+03:00", "2026-05-11T00:00:00+03:00");

        stubSingleMasterHorizonWalk(masterId, day1, day2, List.of(
                templateDay(day1, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                templateDay(day2, LocalTime.of(9, 0), LocalTime.of(17, 0))));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(), any()))
                .thenReturn(List.of(midnightEnding));
        // No free slot on any day → the whole range is walked, so both days' buckets are handed to the calculator.
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(false);

        boolean bookable = slotCalculationService.hasBookableFutureSlot(msa, day1, day2);

        assertThat(bookable)
                .as("calculator stubbed to no free slot → not bookable (verdict is incidental here)")
                .isFalse();

        ArgumentCaptor<LocalDate> dateCaptor = ArgumentCaptor.forClass(LocalDate.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TimeRange>> occCaptor = ArgumentCaptor.forClass(List.class);
        verify(timeSlotCalculator, org.mockito.Mockito.times(2))
                .hasAvailableSlot(dateCaptor.capture(), any(), any(), any(), any(), occCaptor.capture(), any());

        List<LocalDate> dates = dateCaptor.getAllValues();
        List<List<TimeRange>> occupied = occCaptor.getAllValues();
        assertThat(dates).as("both civil days are walked in order").containsExactly(day1, day2);
        assertThat(occupied.get(0))
                .as("day1 (the booking's start day) receives the occupied range")
                .hasSize(1);
        assertThat(occupied.get(1))
                .as("day2 must NOT receive the midnight-ending booking (end is exclusive)")
                .isEmpty();
    }

    @Test
    @DisplayName("occupied bucketing — a multi-day booking occupies EVERY civil day it spans (including interior days)")
    void should_occupyEveryCivilDay_when_bookingSpansMultipleDays() {
        UUID masterId = UUID.randomUUID();
        LocalDate day1 = LocalDate.of(2026, 5, 10);
        LocalDate day2 = LocalDate.of(2026, 5, 11);
        LocalDate day3 = LocalDate.of(2026, 5, 12);
        MasterServiceAssignment msa = activeAssignment(masterId, 60, 0);

        // Booking [day1 22:00, day3 02:00) Kyiv — spans day1, the interior day2, and day3.
        BookingTimeRange multiDay = bookingRange("2026-05-10T22:00:00+03:00", "2026-05-12T02:00:00+03:00");
        TimeRange expected = new TimeRange(
                OffsetDateTime.parse("2026-05-10T22:00:00+03:00").toInstant(),
                OffsetDateTime.parse("2026-05-12T02:00:00+03:00").toInstant());

        stubSingleMasterHorizonWalk(masterId, day1, day3, List.of(
                templateDay(day1, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                templateDay(day2, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                templateDay(day3, LocalTime.of(9, 0), LocalTime.of(17, 0))));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(), any()))
                .thenReturn(List.of(multiDay));
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(false);

        slotCalculationService.hasBookableFutureSlot(msa, day1, day3);

        ArgumentCaptor<LocalDate> dateCaptor = ArgumentCaptor.forClass(LocalDate.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TimeRange>> occCaptor = ArgumentCaptor.forClass(List.class);
        verify(timeSlotCalculator, org.mockito.Mockito.times(3))
                .hasAvailableSlot(dateCaptor.capture(), any(), any(), any(), any(), occCaptor.capture(), any());

        assertThat(dateCaptor.getAllValues())
                .as("all three civil days are walked in order")
                .containsExactly(day1, day2, day3);
        for (int i = 0; i < 3; i++) {
            assertThat(occCaptor.getAllValues().get(i))
                    .as("each spanned civil day (incl. interior day2) receives the multi-day booking range")
                    .containsExactly(expected);
        }
    }

    /**
     * Emulates {@code MasterScheduleService#reduceEffectiveRangeBatch} for the SINGLE-master horizon gate
     * ({@code hasBookableFutureSlot}): invokes the caller's reducer once with {@code days} (a plain list — the
     * verdict may not depend on how the real view materialises) and returns {@code {masterId -> verdict}}.
     */
    private void stubSingleMasterHorizonWalk(
            UUID masterId, LocalDate from, LocalDate to, List<EffectiveDayResponse> days) {
        doAnswer(invocation -> {
            BiFunction<UUID, List<EffectiveDayResponse>, Object> reducer = invocation.getArgument(4);
            return Map.of(masterId, reducer.apply(masterId, days));
        }).when(masterScheduleService)
                .reduceEffectiveRangeBatch(eq(List.of(masterId)), eq(from), eq(to), eq(730L), any());
    }

    // ── Perf #4 — preloaded assignment reuse (no redundant reload on cache miss) ────────────────
    //
    // The @Cacheable wrapper hasBookableFutureSlot(masterId, masterServiceId, preloaded, from, to) must,
    // on a cache MISS (the AOP proxy is inactive in this unit context, so the body always runs), resolve
    // the assignment from `preloaded` when the caller supplies it — never re-issuing
    // findByMasterIdAndIdWithGraph. Only a caller passing null triggers the reload.

    @Test
    @DisplayName("hasBookableFutureSlot(preloaded) — a supplied assignment is reused; findByMasterIdAndIdWithGraph is NOT re-issued")
    void should_reusePreloadedAssignment_withoutReloading_when_preloadedSupplied() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate from = LocalDate.of(2026, 5, 10);
        LocalDate to = LocalDate.of(2026, 5, 17);
        MasterServiceAssignment preloaded = activeAssignment(masterId, 60, 0);

        // No schedule in the window → verdict false, but the reload-avoidance is what this test locks.
        stubSingleMasterHorizonWalk(masterId, from, to, List.of());

        boolean bookable = slotCalculationService.hasBookableFutureSlot(
                masterId, masterServiceId, preloaded, from, to);

        assertThat(bookable)
                .as("no usable schedule in the window → not bookable")
                .isFalse();
        verify(masterServiceRepository, never()).findByMasterIdAndIdWithGraph(any(), any());
    }

    @Test
    @DisplayName("hasBookableFutureSlot(null preloaded) — a null assignment triggers exactly one findByMasterIdAndIdWithGraph reload")
    void should_reloadAssignmentOnce_when_preloadedNull() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate from = LocalDate.of(2026, 5, 10);
        LocalDate to = LocalDate.of(2026, 5, 17);
        MasterServiceAssignment resolved = activeAssignment(masterId, 60, 0);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(resolved));
        stubSingleMasterHorizonWalk(masterId, from, to, List.of());

        slotCalculationService.hasBookableFutureSlot(masterId, masterServiceId, null, from, to);

        verify(masterServiceRepository, org.mockito.Mockito.times(1))
                .findByMasterIdAndIdWithGraph(masterId, masterServiceId);
    }

    // ── getBookableWorkingDays — availability-aware calendar day-gating ─────────────────────────
    //
    // The serviceId-PRESENT mode of GET /masters/{masterId}/working-days. Unlike
    // MasterScheduleService#getClientWorkingDays (schedule shape only), a day is `working` ONLY when a
    // free range that fits the service duration survives the day's bookings AND starts at/after the
    // bookable cutoff AND falls inside the booking horizon. The free-range computation is the same
    // TimeSlotCalculator call getAvailableSlots makes (mocked here; the end-to-end agreement with the
    // slot list is pinned by the integration suite).
    //
    // Clock is fixed at 2026-05-07T00:00:00Z → today (Kyiv) = 2026-05-07, cutoff = 2026-05-07T00:15:00Z.

    @Test
    @DisplayName("should mark a day not-working when the service leaves no free range, and working when it does")
    void should_reflectFreeRanges_when_projectingBookableDays() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate fullDay = LocalDate.of(2026, 5, 20);
        LocalDate openDay = LocalDate.of(2026, 5, 21);
        MasterServiceAssignment msa = activeAssignment(masterId, 60, 0);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveRange(masterId, fullDay, openDay))
                .thenReturn(List.of(
                        templateDay(fullDay, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                        templateDay(openDay, LocalTime.of(9, 0), LocalTime.of(17, 0))));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(), any()))
                .thenReturn(List.of());
        // fullDay: every candidate taken/below cutoff → no bookable slot. openDay: one survives.
        when(timeSlotCalculator.hasAvailableSlot(eq(fullDay), any(), any(), any(), any(), any(), any()))
                .thenReturn(false);
        when(timeSlotCalculator.hasAvailableSlot(eq(openDay), any(), any(), any(), any(), any(), any()))
                .thenReturn(true);

        List<MasterWorkingDayResponse> days = slotCalculationService.getBookableWorkingDays(
                masterId, fullDay, openDay, masterServiceId);

        assertThat(days).containsExactly(
                new MasterWorkingDayResponse(fullDay, false),
                new MasterWorkingDayResponse(openDay, true));
    }

    /**
     * The lead-time floor is now applied INSIDE the slot walk (Perf LOW-2 / MEDIUM-4): the service no
     * longer materialises free ranges and post-filters them, it hands ONE cutoff to
     * {@link TimeSlotCalculator#hasAvailableSlot} and trusts the boolean. This test therefore pins what
     * the service still owns — that the cutoff it passes is exactly {@code now + MIN_MINUTES_AHEAD},
     * derived from the injected clock, and that the SAME instant is used for every day of the projection.
     * That a candidate below the cutoff is actually rejected is pinned in {@code TimeSlotCalculatorTest}.
     */
    @Test
    @DisplayName("should pass one shared now+15min cutoff into the slot walk for every day of the projection")
    void should_passSharedBookableCutoff_when_projectingBookableDays() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate day1 = LocalDate.of(2026, 5, 20);
        LocalDate day2 = LocalDate.of(2026, 5, 21);
        MasterServiceAssignment msa = activeAssignment(masterId, 60, 0);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveRange(masterId, day1, day2))
                .thenReturn(List.of(
                        templateDay(day1, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                        templateDay(day2, LocalTime.of(9, 0), LocalTime.of(17, 0))));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(false);

        slotCalculationService.getBookableWorkingDays(masterId, day1, day2, masterServiceId);

        ArgumentCaptor<Instant> cutoffCaptor = ArgumentCaptor.forClass(Instant.class);
        verify(timeSlotCalculator, org.mockito.Mockito.times(2))
                .hasAvailableSlot(any(), any(), any(), any(), any(), any(), cutoffCaptor.capture());

        assertThat(cutoffCaptor.getAllValues())
                .as("one cutoff — the fixed clock's now + MIN_MINUTES_AHEAD — shared by every walked day")
                .containsOnly(Instant.parse("2026-05-07T00:15:00Z"));
    }

    @Test
    @DisplayName("should mark a day not-working when it lies beyond the 730-day booking horizon")
    void should_markNotWorking_when_dayIsBeyondBookingHorizon() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate lastBookable = LocalDate.of(2026, 5, 7).plusDays(730);
        LocalDate pastHorizon = lastBookable.plusDays(1);
        MasterServiceAssignment msa = activeAssignment(masterId, 60, 0);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveRange(masterId, lastBookable, pastHorizon))
                .thenReturn(List.of(
                        templateDay(lastBookable, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                        templateDay(pastHorizon, LocalTime.of(9, 0), LocalTime.of(17, 0))));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(), any()))
                .thenReturn(List.of());
        // Both days would be bookable — only the horizon separates them.
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(true);

        List<MasterWorkingDayResponse> days = slotCalculationService.getBookableWorkingDays(
                masterId, lastBookable, pastHorizon, masterServiceId);

        assertThat(days).containsExactly(
                new MasterWorkingDayResponse(lastBookable, true),
                new MasterWorkingDayResponse(pastHorizon, false));
        verify(timeSlotCalculator, org.mockito.Mockito.times(1))
                .hasAvailableSlot(eq(lastBookable), any(), any(), any(), any(), any(), any());
        verify(timeSlotCalculator, never())
                .hasAvailableSlot(eq(pastHorizon), any(), any(), any(), any(), any(), any());
    }

    /**
     * Perf HIGH-2 — a past date is answered by date comparison alone. Before the fast path the
     * {@code &&} short-circuited only the FUTURE side (the horizon check), so a past date fell straight
     * into the full slot walk and generated every candidate for the day just to discover each one sits
     * below the cutoff. TODAY must still walk: it can be bookable later in the day.
     */
    @Test
    @DisplayName("should mark a past day not-working WITHOUT walking its slots (past-date fast path)")
    void should_markPastDayNotWorking_withoutWalkingSlots() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate yesterday = LocalDate.of(2026, 5, 6);
        LocalDate today = LocalDate.of(2026, 5, 7);
        MasterServiceAssignment msa = activeAssignment(masterId, 60, 0);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveRange(masterId, yesterday, today))
                .thenReturn(List.of(
                        templateDay(yesterday, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                        templateDay(today, LocalTime.of(9, 0), LocalTime.of(17, 0))));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(true);

        List<MasterWorkingDayResponse> days = slotCalculationService.getBookableWorkingDays(
                masterId, yesterday, today, masterServiceId);

        assertThat(days).containsExactly(
                new MasterWorkingDayResponse(yesterday, false),
                new MasterWorkingDayResponse(today, true));
        verify(timeSlotCalculator, never())
                .hasAvailableSlot(eq(yesterday), any(), any(), any(), any(), any(), any());
        verify(timeSlotCalculator, org.mockito.Mockito.times(1))
                .hasAvailableSlot(eq(today), any(), any(), any(), any(), any(), any());
    }

    // ── Window cap + guard ordering (Perf HIGH-1 / LOW-1) ───────────────────────────────────────

    @Test
    @DisplayName("should reject a serviceId-mode window wider than 63 inclusive dates (400, no DB hit)")
    void should_throwBusinessException_when_serviceIdWindowExceedsCap() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate from = LocalDate.of(2026, 5, 10);
        LocalDate to = from.plusDays(63);

        assertThatThrownBy(() -> slotCalculationService.getBookableWorkingDays(
                masterId, from, to, masterServiceId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("63");

        verifyNoInteractions(masterServiceRepository, masterScheduleService, bookingRepository);
    }

    @Test
    @DisplayName("should accept a serviceId-mode window of exactly 63 inclusive dates (the cap boundary)")
    void should_accept_when_serviceIdWindowIsExactlyAtCap() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate from = LocalDate.of(2026, 5, 10);
        LocalDate to = from.plusDays(62);
        MasterServiceAssignment msa = activeAssignment(masterId, 60, 0);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveRange(masterId, from, to)).thenReturn(List.of());
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(), any()))
                .thenReturn(List.of());

        assertThatCode(() -> slotCalculationService.getBookableWorkingDays(
                masterId, from, to, masterServiceId))
                .doesNotThrowAnyException();
    }

    /**
     * Perf LOW-1 — the range guard is pure in-memory arithmetic over the two caller-supplied dates, so it
     * runs BEFORE the assignment load: a malformed range must not cost a DB round-trip. It leaks nothing
     * about the master (its verdict is identical whether or not the master/service exists), and the
     * assignment is still resolved before any SCHEDULE read — so the working-hours oracle stays closed.
     */
    @Test
    @DisplayName("should validate the date range BEFORE loading the assignment (no DB round-trip on a bad range)")
    void should_validateRange_beforeAnyDbCall() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate from = LocalDate.of(2026, 5, 10);
        LocalDate to = LocalDate.of(2026, 5, 12);
        org.mockito.Mockito.doThrow(new BusinessException("Schedule range start must not be after its end"))
                .when(dateMath).assertExpandable(from, to);

        assertThatThrownBy(() -> slotCalculationService.getBookableWorkingDays(
                masterId, from, to, masterServiceId))
                .isInstanceOf(BusinessException.class);

        verifyNoInteractions(masterServiceRepository, masterScheduleService, bookingRepository);
    }

    @Test
    @DisplayName("should load the window's bookings in ONE query when projecting a multi-day range (no N+1)")
    void should_loadBookingsOnce_when_projectingMultiDayRange() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate from = LocalDate.of(2026, 5, 11);
        LocalDate to = LocalDate.of(2026, 5, 13);
        MasterServiceAssignment msa = activeAssignment(masterId, 60, 0);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveRange(masterId, from, to))
                .thenReturn(List.of(
                        templateDay(from, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                        templateDay(from.plusDays(1), LocalTime.of(9, 0), LocalTime.of(17, 0)),
                        templateDay(to, LocalTime.of(9, 0), LocalTime.of(17, 0))));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(false);

        slotCalculationService.getBookableWorkingDays(masterId, from, to, masterServiceId);

        verify(bookingRepository, org.mockito.Mockito.times(1))
                .findActiveTimeRangesByMasterInRange(eq(masterId), any(), any());
    }

    @Test
    @DisplayName("should mark every day not-working when the master is inactive")
    void should_markAllDaysNotWorking_when_masterIsInactive() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 20);
        Master inactiveMaster = Master.builder().id(masterId).isActive(false).build();
        ServiceDefinition sd = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();
        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(sd)
                .master(inactiveMaster)
                .isActive(true)
                .build();

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveRange(masterId, date, date))
                .thenReturn(List.of(templateDay(date, LocalTime.of(9, 0), LocalTime.of(17, 0))));

        List<MasterWorkingDayResponse> days = slotCalculationService.getBookableWorkingDays(
                masterId, date, date, masterServiceId);

        assertThat(days).containsExactly(new MasterWorkingDayResponse(date, false));
        verify(timeSlotCalculator, never()).hasAvailableSlot(any(), any(), any(), any(), any(), any(), any());
    }

    // ── salon-active gate on the three slot surfaces (2026-08 re-audit LOW) ──────────────
    //
    // SalonService.deactivateSalon does not cascade to masters.is_active, so a closed salon's
    // master still passes Master::isActive and used to keep advertising slots that the (now
    // hardened) create paths reject. These pin MasterBookability's salon term on each surface —
    // a dead-CTA fix; the security boundary is the create paths, tested in BookingServiceTest /
    // AppointmentServiceTest / MasterRepositoryBookingSlugTest.

    @Test
    @DisplayName("should return no slots when the master's salon was deactivated, even though the "
            + "master row itself is still active")
    void should_returnNoSlots_when_masterSalonIsDeactivated() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 20);
        MasterServiceAssignment msa = assignmentOfSalonMaster(masterId, masterServiceId, false);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));

        List<AvailableSlotResponse> slots =
                slotCalculationService.getAvailableSlots(masterId, date, masterServiceId);

        assertThat(slots)
                .as("a closed salon's master must not advertise bookable slots")
                .isEmpty();
        verify(timeSlotCalculator, never()).calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("should mark every day not-working when the master's salon was deactivated")
    void should_markAllDaysNotWorking_when_masterSalonIsDeactivated() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 20);
        MasterServiceAssignment msa = assignmentOfSalonMaster(masterId, masterServiceId, false);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(msa));
        when(masterScheduleService.resolveEffectiveRange(masterId, date, date))
                .thenReturn(List.of(templateDay(date, LocalTime.of(9, 0), LocalTime.of(17, 0))));

        List<MasterWorkingDayResponse> days = slotCalculationService.getBookableWorkingDays(
                masterId, date, date, masterServiceId);

        assertThat(days).containsExactly(new MasterWorkingDayResponse(date, false));
        verify(timeSlotCalculator, never()).hasAvailableSlot(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("hasBookableFutureSlot is false when the master's salon was deactivated (catalogue gate)")
    void should_returnNotBookable_when_masterSalonIsDeactivated() {
        UUID masterId = UUID.randomUUID();
        LocalDate from = LocalDate.of(2026, 5, 20);
        MasterServiceAssignment msa = assignmentOfSalonMaster(masterId, UUID.randomUUID(), false);

        boolean bookable = slotCalculationService.hasBookableFutureSlot(msa, from, from.plusDays(30));

        assertThat(bookable)
                .as("the catalogue/master-list gate must not surface a closed salon's master")
                .isFalse();
        // The verdict short-circuits before any schedule or booking load.
        verifyNoInteractions(masterScheduleService);
    }

    @Test
    @DisplayName("hasBookableFutureSlot still evaluates a master whose salon is ACTIVE — the salon "
            + "term must not reject every salon-employed master")
    void should_stillEvaluate_when_masterSalonIsActive() {
        UUID masterId = UUID.randomUUID();
        LocalDate from = LocalDate.of(2026, 5, 20);
        LocalDate to = from.plusDays(30);
        MasterServiceAssignment msa = assignmentOfSalonMaster(masterId, UUID.randomUUID(), true);

        stubSingleMasterHorizonWalk(masterId, from, to, List.of());

        slotCalculationService.hasBookableFutureSlot(msa, from, to);

        // Reaching the schedule resolver at all proves the guard let an OPEN salon's master through
        // — the assertion that matters, since an over-broad guard would silently empty the catalogue.
        verify(masterScheduleService).reduceEffectiveRangeBatch(eq(List.of(masterId)), eq(from), eq(to), eq(730L), any());
    }

    /** An ACTIVE salon-employed master's active assignment, with the salon's flag parameterised. */
    private static MasterServiceAssignment assignmentOfSalonMaster(
            UUID masterId, UUID masterServiceId, boolean salonActive) {
        Master master = Master.builder().id(masterId).isActive(true).build();
        master.setSalon(com.beautica.salon.entity.Salon.builder()
                .cityId(TestConstants.DEFAULT_TEST_CITY_ID)
                .id(UUID.randomUUID())
                .isActive(salonActive)
                .build());
        ServiceDefinition sd = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();
        return MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(sd)
                .master(master)
                .isActive(true)
                .build();
    }

    @Test
    @DisplayName("should throw NotFound when the serviceId does not belong to the master")
    void should_throwNotFound_when_serviceDoesNotBelongToMaster() {
        UUID masterId = UUID.randomUUID();
        UUID foreignServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 20);

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, foreignServiceId))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> slotCalculationService.getBookableWorkingDays(
                masterId, date, date, foreignServiceId))
                .isInstanceOf(NotFoundException.class);

        verifyNoInteractions(masterScheduleService);
    }

    // ── ServiceBookability: active assignment, DEACTIVATED definition (no cascade) ─────────────

    @Test
    @DisplayName("slots: an ACTIVE assignment whose service DEFINITION is deactivated → the same 404 as an inactive one")
    void should_throwNotFound_when_assignmentActiveButDefinitionDeactivated() {
        UUID masterId = UUID.randomUUID();
        MasterServiceAssignment retired = activeAssignment(masterId, 60, 0);
        retired.getServiceDefinition().setActive(false);
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, retired.getId()))
                .thenReturn(Optional.of(retired));

        assertThatThrownBy(() -> slotCalculationService.getAvailableSlots(
                masterId, LocalDate.of(2026, 5, 8), retired.getId()))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("masterService not found");

        verifyNoInteractions(masterScheduleService);
    }

    @Test
    @DisplayName("slots (batched): a chained ACTIVE assignment whose DEFINITION is deactivated → the same 404")
    void should_throwNotFound_when_chainedAssignmentDefinitionDeactivatedInBatch() {
        UUID masterId = UUID.randomUUID();
        UUID serviceA = UUID.randomUUID();
        UUID serviceB = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 8);
        MasterServiceAssignment retired = assignment(masterId, serviceB, 60, 0);
        retired.getServiceDefinition().setActive(false);
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceA, serviceB)))
                .thenReturn(List.of(assignment(masterId, serviceA, 60, 0), retired));

        assertThatThrownBy(() ->
                slotCalculationService.getBookableWorkingDays(masterId, date, date, List.of(serviceA, serviceB)))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("masterService not found");

        verifyNoInteractions(masterScheduleService);
    }

    @Test
    @DisplayName("catalogue gate: hasBookableFutureSlot is false for an ACTIVE assignment whose DEFINITION is deactivated")
    void should_reportNotBookable_when_assignmentActiveButDefinitionDeactivated() {
        UUID masterId = UUID.randomUUID();
        MasterServiceAssignment retired = activeAssignment(masterId, 60, 0);
        retired.getServiceDefinition().setActive(false);

        boolean bookable = slotCalculationService.hasBookableFutureSlot(
                retired, LocalDate.of(2026, 5, 8), LocalDate.of(2026, 5, 9));

        assertThat(bookable).isFalse();
        verifyNoInteractions(masterScheduleService);
    }

    /**
     * Security LOW-1 — a DEACTIVATED assignment must be indistinguishable from an unknown / foreign one:
     * all three answer 404. The previous 400 ("master service is inactive") handed a caller holding a
     * stale id a two-valued oracle — 400 meant "soft-deleted but still on THIS master", 404 meant
     * "removed or never existed". {@link NotFoundException} is a subclass-independent assertion here:
     * {@code BusinessException} would NOT satisfy it.
     */
    @Test
    @DisplayName("should throw NotFound (not 400) when the master service assignment is inactive")
    void should_throwNotFound_when_assignmentIsInactive() {
        UUID masterId = UUID.randomUUID();
        UUID masterServiceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 20);
        ServiceDefinition sd = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();
        MasterServiceAssignment inactive = MasterServiceAssignment.builder()
                .id(masterServiceId)
                .serviceDefinition(sd)
                .master(ACTIVE_MASTER)
                .isActive(false)
                .build();

        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId))
                .thenReturn(Optional.of(inactive));

        assertThatThrownBy(() -> slotCalculationService.getBookableWorkingDays(
                masterId, date, date, masterServiceId))
                .isInstanceOf(NotFoundException.class);

        verifyNoInteractions(masterScheduleService);
    }

    // ── BE-2: multi-service single-visit (List<UUID>) slot list + calendar day-gate ─────────────

    @Test
    @DisplayName("should size the slot to the SUM of the chained services' effective durations (D4 buffers)")
    void should_sumEffectiveDurations_when_multipleServicesRequested() {
        UUID masterId = UUID.randomUUID();
        UUID serviceA = UUID.randomUUID();
        UUID serviceB = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 8);

        // Service A: 60 + 10 buffer = 70. Service B: 45 + 15 buffer = 60. D4 total = 130.
        MasterServiceAssignment a = assignment(masterId, serviceA, 60, 10);
        MasterServiceAssignment b = assignment(masterId, serviceB, 45, 15);
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceA, serviceB)))
                .thenReturn(List.of(b, a));
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(templateDay(date, LocalTime.of(9, 0), LocalTime.of(18, 0)));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(any(), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        slotCalculationService.getAvailableSlots(masterId, date, List.of(serviceA, serviceB));

        ArgumentCaptor<Duration> durationCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(timeSlotCalculator).calculateAvailableSlots(
                any(), any(), any(), durationCaptor.capture(), any(), any(), any());
        assertThat(durationCaptor.getValue()).isEqualTo(Duration.ofMinutes(130));
    }

    @Test
    @DisplayName("should size the day-gate block to the SUM of the chained services' effective durations")
    void should_sumEffectiveDurations_when_multipleServicesRequested_forWorkingDays() {
        UUID masterId = UUID.randomUUID();
        UUID serviceA = UUID.randomUUID();
        UUID serviceB = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 8);

        MasterServiceAssignment a = assignment(masterId, serviceA, 60, 0);
        MasterServiceAssignment b = assignment(masterId, serviceB, 90, 0);
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceA, serviceB)))
                .thenReturn(List.of(b, a));
        when(masterScheduleService.resolveEffectiveRange(masterId, date, date))
                .thenReturn(List.of(templateDay(date, LocalTime.of(9, 0), LocalTime.of(18, 0))));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(true);

        slotCalculationService.getBookableWorkingDays(masterId, date, date, List.of(serviceA, serviceB));

        ArgumentCaptor<Duration> durationCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(timeSlotCalculator).hasAvailableSlot(
                any(), any(), any(), durationCaptor.capture(), any(), any(), any());
        assertThat(durationCaptor.getValue()).isEqualTo(Duration.ofMinutes(150));
    }

    @Test
    @DisplayName("should throw 400 when the SUMMED chained duration exceeds the 600-minute cap")
    void should_throw400_when_summedDurationExceedsMaximum() {
        UUID masterId = UUID.randomUUID();
        UUID serviceA = UUID.randomUUID();
        UUID serviceB = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 8);

        // 400 + 0 = 400 each; summed = 800 > 600. Neither alone would exceed the cap.
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceA, serviceB)))
                .thenReturn(List.of(assignment(masterId, serviceA, 400, 0), assignment(masterId, serviceB, 400, 0)));

        assertThatThrownBy(() ->
                slotCalculationService.getAvailableSlots(masterId, date, List.of(serviceA, serviceB)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("exceeds maximum");

        verifyNoInteractions(masterScheduleService);
        verify(timeSlotCalculator, never()).calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("should throw NotFound when any chained service is unknown/foreign/inactive")
    void should_throwNotFound_when_anyChainedServiceIsInvalid() {
        UUID masterId = UUID.randomUUID();
        UUID serviceA = UUID.randomUUID();
        UUID serviceB = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 8);

        // The batch returns only A — B is unknown/foreign, so the shortfall must 404.
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceA, serviceB)))
                .thenReturn(List.of(assignment(masterId, serviceA, 60, 0)));

        assertThatThrownBy(() ->
                slotCalculationService.getAvailableSlots(masterId, date, List.of(serviceA, serviceB)))
                .isInstanceOf(NotFoundException.class);

        verifyNoInteractions(masterScheduleService);
    }

    @Test
    @DisplayName("multi-service assignments: ONE batch query over distinct ids, mapped back in order with duplicates (phase 387 audit)")
    void should_batchLoadAndPreserveOrderAndDuplicates_when_chainRepeatsAService() {
        UUID masterId = UUID.randomUUID();
        UUID serviceA = UUID.randomUUID();
        UUID serviceB = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 8);
        // A = 60 + 10 = 70, B = 45 + 15 = 60; chain [A, B, A] = 200 — the duplicate must count twice.
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceA, serviceB)))
                .thenReturn(List.of(assignment(masterId, serviceB, 45, 15), assignment(masterId, serviceA, 60, 10)));
        when(masterScheduleService.resolveEffectiveRange(masterId, date, date))
                .thenReturn(List.of(templateDay(date, LocalTime.of(9, 0), LocalTime.of(18, 0))));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(eq(masterId), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(true);

        slotCalculationService.getBookableWorkingDays(masterId, date, date, List.of(serviceA, serviceB, serviceA));

        ArgumentCaptor<Duration> durationCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(timeSlotCalculator).hasAvailableSlot(
                any(), any(), any(), durationCaptor.capture(), any(), any(), any());
        assertThat(durationCaptor.getValue()).isEqualTo(Duration.ofMinutes(200));
        verify(masterServiceRepository).findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceA, serviceB));
        verify(masterServiceRepository, never()).findByMasterIdAndIdWithGraph(any(), any());
    }

    @Test
    @DisplayName("multi-service assignments: an INACTIVE chained service returned by the batch → the same 404 (phase 387 audit)")
    void should_throwNotFound_when_chainedServiceIsInactiveInBatch() {
        UUID masterId = UUID.randomUUID();
        UUID serviceA = UUID.randomUUID();
        UUID serviceB = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 8);
        MasterServiceAssignment inactive = mock(MasterServiceAssignment.class);
        when(inactive.isActive()).thenReturn(false);
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceA, serviceB)))
                .thenReturn(List.of(assignment(masterId, serviceA, 60, 0), inactive));

        assertThatThrownBy(() ->
                slotCalculationService.getBookableWorkingDays(masterId, date, date, List.of(serviceA, serviceB)))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("masterService not found");

        verifyNoInteractions(masterScheduleService);
    }

    @Test
    @DisplayName("multi-service assignments: a null element → 404 before any query (phase 387 audit)")
    void should_throwNotFound_when_chainContainsNullId() {
        UUID masterId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 8);
        List<UUID> withNull = java.util.Arrays.asList(UUID.randomUUID(), null);

        assertThatThrownBy(() -> slotCalculationService.getAvailableSlots(masterId, date, withNull))
                .isInstanceOf(NotFoundException.class);

        verifyNoInteractions(masterServiceRepository, masterScheduleService);
    }

    @Test
    @DisplayName("should throw 400 when the serviceId list is empty")
    void should_throw400_when_serviceIdListEmpty() {
        UUID masterId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 8);

        assertThatThrownBy(() ->
                slotCalculationService.getAvailableSlots(masterId, date, List.<UUID>of()))
                .isInstanceOf(BusinessException.class);

        verifyNoInteractions(masterServiceRepository);
        verifyNoInteractions(masterScheduleService);
    }

    @Test
    @DisplayName("should throw 400 when the chained service list exceeds the per-visit cap")
    void should_throw400_when_serviceIdListExceedsCap() {
        UUID masterId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 8);
        List<UUID> tooMany = java.util.stream.Stream
                .generate(UUID::randomUUID)
                .limit(SlotCalculationService.MAX_SERVICES_PER_VISIT + 1)
                .toList();

        assertThatThrownBy(() ->
                slotCalculationService.getAvailableSlots(masterId, date, tooMany))
                .isInstanceOf(BusinessException.class);

        verifyNoInteractions(masterServiceRepository);
        verifyNoInteractions(masterScheduleService);
    }

    @Test
    @DisplayName("1-element list routes to the identical single-service duration (byte-for-byte)")
    void should_matchSingleService_when_listHasOneElement() {
        UUID masterId = UUID.randomUUID();
        UUID serviceA = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 5, 8);

        // 60 + 30 buffer = 90 — the same value the single-arg overload would compute.
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, serviceA))
                .thenReturn(Optional.of(assignment(masterId, serviceA, 60, 30)));
        when(masterScheduleService.resolveEffectiveDay(masterId, date))
                .thenReturn(templateDay(date, LocalTime.of(9, 0), LocalTime.of(18, 0)));
        when(bookingRepository.findActiveTimeRangesByMasterInRange(any(), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.calculateAvailableSlots(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        slotCalculationService.getAvailableSlots(masterId, date, List.of(serviceA));

        ArgumentCaptor<Duration> durationCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(timeSlotCalculator).calculateAvailableSlots(
                any(), any(), any(), durationCaptor.capture(), any(), any(), any());
        assertThat(durationCaptor.getValue()).isEqualTo(Duration.ofMinutes(90));
    }

    // ════════════════════════════════════════════════════════════════════════════════════════
    // Staff slot-list exposure — the zero-lead list must never reach a client-facing route
    // ════════════════════════════════════════════════════════════════════════════════════════

    /**
     * <b>Source-tree scan, deliberately</b> (security LOW, 2026-08-18).
     * {@code getStaffAvailableSlots} generates slots at a {@code Duration.ZERO} lead-time floor
     * instead of the client's 15 minutes, and it is a {@code public} method on an injectable
     * {@code @Service} — public because {@code @Transactional} is proxy-based and package-private
     * would silently disable it, so visibility cannot express the constraint. A
     * {@code @RestController} that {@code @Autowired}s {@code SlotCalculationService} and returns
     * this list would offer self-service clients slots inside the window they are then 400'd for
     * booking — the "API offers what it will not accept" defect {@code BookingWindow} exists to
     * prevent.
     *
     * <p>No runtime assertion can catch that, so this asserts the only thing that can be asserted:
     * no controller in the tree names either staff-floor entry point. When Phase 22.4/22.5 adds a
     * genuinely staff-only slot endpoint, this test is the place to record the exemption — with the
     * role gate that justifies it — rather than a line to delete quietly.
     */
    @Test
    @DisplayName("no @RestController references the zero-lead staff slot entry points")
    void should_haveNoControllerCaller_when_scanningForGetStaffAvailableSlots() throws IOException {
        Path sourceRoot = Path.of("src/main/java/com/beautica");
        assertThat(sourceRoot).as("scan root must exist, or this test proves nothing").exists();

        List<Path> controllers;
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            controllers = files
                    .filter(f -> f.getFileName().toString().endsWith(".java"))
                    .filter(f -> CONTROLLER_ANNOTATION.matcher(read(f)).find())
                    .toList();
        }
        // Falsify-the-gate guard: a scan that matched nothing would pass vacuously forever.
        assertThat(controllers).as("the scan must actually find the project's controllers").isNotEmpty();

        List<String> offenders = controllers.stream()
                .filter(f -> read(f).contains("getStaffAvailableSlots")
                        || read(f).contains("isStaffSlotAvailable")
                        || read(f).contains("isStaffVisitSlotAvailable"))
                .map(Path::toString)
                .sorted()
                .toList();

        assertThat(offenders)
                .as("the STAFF slot floor is 0 minutes; exposing it on a client-reachable route "
                        + "offers slots the create path rejects")
                .isEmpty();
    }

    /**
     * A {@code @RestController} / {@code @Controller} annotation on a TYPE declaration — anchored to
     * the start of a line, so a Javadoc or comment that merely names the annotation (as
     * {@code SlotCalculationService}'s own contract note does) is not mistaken for one.
     */
    private static final java.util.regex.Pattern CONTROLLER_ANNOTATION =
            java.util.regex.Pattern.compile("^@(Rest)?Controller\\b", java.util.regex.Pattern.MULTILINE);

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ── filterBookableAssignmentsBatch — the batched catalogue gate, exercised DIRECTLY ────────
    //
    // Phase-302 re-audit LOW-3: every other reference to this method across src/test is a Mockito
    // STUB, so nothing invoked the real body. That made the HashMap<Duration,Boolean> memoisation
    // added last round unpinned: it is provably neutral TODAY only because hasFreeFutureSlot's
    // verdict is a pure function of effectiveDuration, and nothing asserted that. A future edit
    // giving hasFreeFutureSlot or effectiveDuration a per-assignment dependency beyond Duration
    // would make the memo serve a WRONG bookability verdict — advertising an unbookable service
    // in the salon catalogue — while every suite stayed green.
    //
    // Phase 315: this method is now genuinely the batched gate its name always claimed to be — it
    // resolves every master in ONE reduceEffectiveRangeBatch call and ONE
    // findActiveTimeRangesByMasterIdsInRange call, not one master-scoped call per invocation as the
    // pre-315 filterBookableAssignments(UUID, List) did (which this section comment used to describe
    // inaccurately).

    /** The whole booking horizon the method computes internally: today(Kyiv) … today + 180. */
    private static final LocalDate FILTER_TODAY = LocalDate.of(2026, 5, 7);
    private static final LocalDate FILTER_HORIZON = FILTER_TODAY.plusDays(730);

    /**
     * Active assignment carrying a per-master {@code durationOverrideMinutes}, the OTHER route to
     * an effective duration ({@link SlotCalculationService#effectiveDuration} prefers it over the
     * definition's {@code baseDurationMinutes}).
     */
    private static MasterServiceAssignment overriddenAssignment(
            UUID masterId, int baseMinutes, int overrideMinutes, int bufferMinutes) {
        Master master = Master.builder().id(masterId).isActive(true).build();
        ServiceDefinition sd = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(baseMinutes)
                .bufferMinutesAfter(bufferMinutes)
                .isActive(true)
                .build();
        return MasterServiceAssignment.builder()
                .id(UUID.randomUUID())
                .serviceDefinition(sd)
                .master(master)
                .durationOverrideMinutes(overrideMinutes)
                .isActive(true)
                .build();
    }

    /**
     * One working day, no bookings, and a calculator that answers the REAL question — does this
     * duration fit the window — so the filter's verdict is driven by duration and nothing else.
     * Stubs the BATCHED loaders with a singleton {@code masterId} list, mirroring exactly what
     * {@code filterBookableAssignmentsBatch} issues for a call carrying only this one loaded master.
     */
    /**
     * Emulates {@code MasterScheduleService#reduceEffectiveRangeBatch} on the mock: invoke the
     * caller's reducer once per requested master, with that master's days (an all-{@code NO_SCHEDULE}
     * stand-in — here just an empty list — for a master {@code daysByMaster} does not mention).
     *
     * <p>The real method hands the reducer a LAZILY folding list; a plain {@code List} is a faithful
     * stand-in here, precisely because the gate's verdict may not depend on how the list
     * materialises — every verdict case in this file is therefore unaffected by the 2026-09-15 fold
     * bound, which is itself part of the claim. The bound is measured where both halves are real:
     * {@code MasterScheduleServiceTest.should_foldLazily_when_theReducerStopsAtTheFirstDay} pins the
     * primitive, {@code SalonCatalogueBatchLoadIT} cases 14/14b pin it through the production gate.
     *
     * <p>{@code from}/{@code to} stay pinned to the horizon the method computes internally, so a
     * regression in that arithmetic still surfaces as an unstubbed (null-returning) call.
     */
    private void stubReduceEffectiveRangeBatch(Map<UUID, List<EffectiveDayResponse>> daysByMaster) {
        doAnswer(invocation -> {
            Collection<UUID> masterIds = invocation.getArgument(0);
            BiFunction<UUID, List<EffectiveDayResponse>, Object> reducer = invocation.getArgument(4);
            Map<UUID, Object> reduced = new LinkedHashMap<>();
            for (UUID masterId : masterIds) {
                reduced.put(masterId,
                        reducer.apply(masterId, daysByMaster.getOrDefault(masterId, List.of())));
            }
            return reduced;
        }).when(masterScheduleService)
                .reduceEffectiveRangeBatch(any(), eq(FILTER_TODAY), eq(FILTER_HORIZON), anyLong(), any());
    }

    private void stubFilterEnvironment(UUID masterId, LocalDate workingDay, long fittingMinutes) {
        stubReduceEffectiveRangeBatch(Map.of(masterId,
                List.of(templateDay(workingDay, LocalTime.of(9, 0), LocalTime.of(17, 0)))));
        when(bookingRepository.findActiveTimeRangesByMasterIdsInRange(
                aryEq(new UUID[] {masterId}), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> ((Duration) inv.getArgument(3)).toMinutes() <= fittingMinutes);
    }

    @Test
    @DisplayName("filterBookableAssignmentsBatch drops the assignment whose duration finds no slot and keeps the one that fits")
    void should_dropOnlyTheUnbookableDuration_when_filteringAssignments() {
        UUID masterId = UUID.randomUUID();
        MasterServiceAssignment fits = activeAssignment(masterId, 30, 0);
        MasterServiceAssignment tooLong = activeAssignment(masterId, 300, 0);
        // The day is 9:00–17:00, so 30 minutes fits and 300 does not.
        stubFilterEnvironment(masterId, FILTER_TODAY.plusDays(1), 120);

        Map<UUID, List<MasterServiceAssignment>> bookable = slotCalculationService
                .filterBookableAssignmentsBatch(Map.of(masterId, List.of(tooLong, fits)));

        assertThat(bookable.get(masterId))
                .as("only the assignment whose effective duration fits the day survives the gate, "
                        + "and the survivor keeps the caller's ordering")
                .containsExactly(fits);
    }

    @Test
    @DisplayName("filterBookableAssignmentsBatch gives the SAME verdict to two assignments reaching one effective duration by different routes")
    void should_giveSameVerdict_when_twoAssignmentsShareAnEffectiveDurationByDifferentRoutes() {
        UUID masterId = UUID.randomUUID();
        // 60 minutes via a per-master override on a 15-minute definition…
        MasterServiceAssignment viaOverride = overriddenAssignment(masterId, 15, 60, 0);
        // …and 60 minutes via the definition's own base duration, no override.
        MasterServiceAssignment viaBaseDuration = activeAssignment(masterId, 60, 0);
        stubFilterEnvironment(masterId, FILTER_TODAY.plusDays(1), 120);

        Map<UUID, List<MasterServiceAssignment>> bookable = slotCalculationService
                .filterBookableAssignmentsBatch(Map.of(masterId, List.of(viaOverride, viaBaseDuration)));

        assertThat(bookable.get(masterId))
                .as("the memo keys on Duration alone, so the two routes to 60 minutes MUST agree — "
                        + "a per-assignment dependency sneaking into effectiveDuration or "
                        + "hasFreeFutureSlot would make one of these verdicts a lie")
                .containsExactly(viaOverride, viaBaseDuration);

        ArgumentCaptor<Duration> durationCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(timeSlotCalculator, org.mockito.Mockito.times(1))
                .hasAvailableSlot(any(), any(), any(), durationCaptor.capture(), any(), any(), any());
        assertThat(durationCaptor.getValue())
                .as("ONE walk per distinct effective duration — the memoisation invariant itself")
                .isEqualTo(Duration.ofMinutes(60));
    }

    @Test
    @DisplayName("filterBookableAssignmentsBatch short-circuits on an empty candidate list without touching the schedule or bookings")
    void should_returnEmptyWithoutLoading_when_noCandidateAssignments() {
        UUID masterId = UUID.randomUUID();

        Map<UUID, List<MasterServiceAssignment>> bookable =
                slotCalculationService.filterBookableAssignmentsBatch(Map.of(masterId, List.of()));

        assertThat(bookable.get(masterId)).isEmpty();
        verifyNoInteractions(masterScheduleService, bookingRepository, timeSlotCalculator);
    }

    @Test
    @DisplayName("filterBookableAssignmentsBatch (Phase 315 D3.3, widened): an empty-assignment master "
            + "costs ZERO loader calls while a sibling master in the SAME batch call DOES load")
    void should_costZeroLoaderCalls_when_oneMasterHasNoCandidateAssignmentsButSiblingsLoad() {
        UUID emptyMasterId = UUID.randomUUID();
        UUID loadedMasterId = UUID.randomUUID();
        MasterServiceAssignment loadedAssignment = activeAssignment(loadedMasterId, 30, 0);
        stubFilterEnvironment(loadedMasterId, FILTER_TODAY.plusDays(1), 120);

        Map<UUID, List<MasterServiceAssignment>> input = new LinkedHashMap<>();
        input.put(emptyMasterId, List.of());
        input.put(loadedMasterId, List.of(loadedAssignment));

        Map<UUID, List<MasterServiceAssignment>> bookable =
                slotCalculationService.filterBookableAssignmentsBatch(input);

        assertThat(bookable.get(emptyMasterId))
                .as("D3 — every requested master gets an entry, even one that never loaded")
                .isEmpty();
        assertThat(bookable.get(loadedMasterId))
                .as("the sibling master's real assignment must still be evaluated in the SAME call")
                .containsExactly(loadedAssignment);

        // The single-master filterBookableAssignments(UUID, List) short-circuit could only prove
        // "zero interactions for THIS master" because it was the only master in the call. The batch
        // signature makes the SHARPER claim expressible for the first time: the empty master costs
        // zero loader calls while another master in the SAME invocation genuinely loads — pinned by
        // asserting the masterIds argument to both batched loaders excludes emptyMasterId entirely.
        verify(masterScheduleService).reduceEffectiveRangeBatch(
                eq(List.of(loadedMasterId)), eq(FILTER_TODAY), eq(FILTER_HORIZON), anyLong(), any());
        verify(bookingRepository).findActiveTimeRangesByMasterIdsInRange(
                aryEq(new UUID[] {loadedMasterId}), any(), any());
        verifyNoMoreInteractions(masterScheduleService, bookingRepository, timeSlotCalculator);
    }

    @Test
    @DisplayName("filterBookableAssignmentsBatch loads bookings per chunk and still finds a free slot that lies in a later chunk")
    void should_loadNextChunkAndReturnBookable_when_firstFreeSlotIsBeyondTheFirstChunk() {
        UUID masterId = UUID.randomUUID();
        MasterServiceAssignment assignment = activeAssignment(masterId, 30, 0);
        LocalDate fullDay = FILTER_TODAY.plusDays(1);
        LocalDate freeDay = FILTER_TODAY.plusDays(40);
        stubReduceEffectiveRangeBatch(Map.of(masterId, List.of(
                templateDay(fullDay, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                templateDay(freeDay, LocalTime.of(9, 0), LocalTime.of(17, 0)))));
        when(bookingRepository.findActiveTimeRangesByMasterIdsInRange(
                aryEq(new UUID[] {masterId}), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> freeDay.equals(inv.getArgument(0)));

        Map<UUID, List<MasterServiceAssignment>> bookable = slotCalculationService
                .filterBookableAssignmentsBatch(Map.of(masterId, List.of(assignment)));

        assertThat(bookable.get(masterId)).containsExactly(assignment);
        ZoneId kyiv = ZoneId.of("Europe/Kyiv");
        verify(bookingRepository).findActiveTimeRangesByMasterIdsInRange(
                aryEq(new UUID[] {masterId}),
                eq(FILTER_TODAY.atStartOfDay(kyiv).toOffsetDateTime()),
                eq(FILTER_TODAY.plusDays(31).atStartOfDay(kyiv).toOffsetDateTime()));
        verify(bookingRepository).findActiveTimeRangesByMasterIdsInRange(
                aryEq(new UUID[] {masterId}),
                eq(FILTER_TODAY.plusDays(31).atStartOfDay(kyiv).toOffsetDateTime()),
                eq(FILTER_TODAY.plusDays(93).atStartOfDay(kyiv).toOffsetDateTime()));
        verify(bookingRepository, never()).findActiveTimeRangesByMasterIdsInRange(
                any(), eq(FILTER_TODAY.plusDays(93).atStartOfDay(kyiv).toOffsetDateTime()), any());
    }

    @Test
    @DisplayName("filterBookableAssignmentsBatch loads only the window a walk lands in, never the windows it jumps over")
    void should_notLoadIntermediateWindow_when_walkJumpsPastIt() {
        UUID masterId = UUID.randomUUID();
        MasterServiceAssignment assignment = activeAssignment(masterId, 30, 0);
        LocalDate fullDay = FILTER_TODAY.plusDays(1);
        LocalDate farDay = FILTER_TODAY.plusDays(100);
        stubReduceEffectiveRangeBatch(Map.of(masterId, List.of(
                templateDay(fullDay, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                templateDay(farDay, LocalTime.of(9, 0), LocalTime.of(17, 0)))));
        when(bookingRepository.findActiveTimeRangesByMasterIdsInRange(
                aryEq(new UUID[] {masterId}), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> farDay.equals(inv.getArgument(0)));

        Map<UUID, List<MasterServiceAssignment>> bookable = slotCalculationService
                .filterBookableAssignmentsBatch(Map.of(masterId, List.of(assignment)));

        assertThat(bookable.get(masterId)).containsExactly(assignment);
        ZoneId kyiv = ZoneId.of("Europe/Kyiv");
        // windows are [0,31) [31,93) [93,217): day 100 lies in the third, so the second is never read.
        verify(bookingRepository).findActiveTimeRangesByMasterIdsInRange(
                aryEq(new UUID[] {masterId}),
                eq(FILTER_TODAY.atStartOfDay(kyiv).toOffsetDateTime()),
                eq(FILTER_TODAY.plusDays(31).atStartOfDay(kyiv).toOffsetDateTime()));
        verify(bookingRepository).findActiveTimeRangesByMasterIdsInRange(
                aryEq(new UUID[] {masterId}),
                eq(FILTER_TODAY.plusDays(93).atStartOfDay(kyiv).toOffsetDateTime()),
                eq(FILTER_TODAY.plusDays(217).atStartOfDay(kyiv).toOffsetDateTime()));
        verify(bookingRepository, never()).findActiveTimeRangesByMasterIdsInRange(
                any(), eq(FILTER_TODAY.plusDays(31).atStartOfDay(kyiv).toOffsetDateTime()), any());
        verify(bookingRepository, times(2)).findActiveTimeRangesByMasterIdsInRange(any(), any(), any());
    }

    @Test
    @DisplayName("a booking and a calendar note spanning a window boundary are seen once by every covered day on both sides")
    void should_seeBookingAndNoteOnceOnEachSide_when_theySpanAWindowBoundary() {
        UUID masterId = UUID.randomUUID();
        MasterServiceAssignment assignment = activeAssignment(masterId, 30, 0);
        ZoneId kyiv = ZoneId.of("Europe/Kyiv");
        LocalDate day30 = FILTER_TODAY.plusDays(30);
        LocalDate day31 = FILTER_TODAY.plusDays(31);
        LocalDate day32 = FILTER_TODAY.plusDays(32);
        // windows are [0,31) and [31,93): the boundary lies between day 30 and day 31.
        Instant bookingStart = day30.atTime(20, 0).atZone(kyiv).toInstant();
        Instant bookingEnd = day32.atTime(2, 0).atZone(kyiv).toInstant();
        Instant noteStart = day30.atTime(22, 0).atZone(kyiv).toInstant();
        Instant noteEnd = day31.atTime(3, 0).atZone(kyiv).toInstant();
        BookingMasterTimeRanges booking = bookingRow(masterId, bookingStart, bookingEnd);
        com.beautica.master.timeblock.repository.TimeBlockMasterRange note =
                mock(com.beautica.master.timeblock.repository.TimeBlockMasterRange.class);
        when(note.getMasterId()).thenReturn(masterId);
        when(note.getStartsAt()).thenReturn(noteStart);
        when(note.getEndsAt()).thenReturn(noteEnd);
        // both windows return the overlapping rows, exactly as the real overlap query does.
        when(bookingRepository.findActiveTimeRangesByMasterIdsInRange(aryEq(new UUID[] {masterId}), any(), any()))
                .thenReturn(List.of(booking));
        when(timeBlockRepository.findRangesOverlappingForMasters(aryEq(new UUID[] {masterId}), any(), any()))
                .thenReturn(List.of(note));
        stubReduceEffectiveRangeBatch(Map.of(masterId, List.of(
                templateDay(day30, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                templateDay(day31, LocalTime.of(9, 0), LocalTime.of(17, 0)),
                templateDay(day32, LocalTime.of(9, 0), LocalTime.of(17, 0)))));
        Map<LocalDate, List<com.beautica.common.util.TimeSlotCalculator.TimeRange>> seen = new java.util.HashMap<>();
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    seen.putIfAbsent(inv.getArgument(0), inv.getArgument(5));
                    return false;
                });

        slotCalculationService.filterBookableAssignmentsBatch(Map.of(masterId, List.of(assignment)));

        assertThat(seen.get(day30)).as("day 30: booking + clipped note, once each").hasSize(2);
        assertThat(seen.get(day31)).as("day 31: booking + clipped note, once each").hasSize(2);
        assertThat(seen.get(day32)).as("day 32: booking only, once").hasSize(1);
        assertThat(seen.get(day32).get(0).end()).isEqualTo(bookingEnd);
    }

    @Test
    @DisplayName("filterBookableAssignmentsBatch loads only the first chunk when the walk stops inside it")
    void should_loadOnlyFirstChunk_when_firstDayIsBookable() {
        UUID masterId = UUID.randomUUID();
        MasterServiceAssignment assignment = activeAssignment(masterId, 30, 0);
        stubFilterEnvironment(masterId, FILTER_TODAY.plusDays(1), 120);

        slotCalculationService.filterBookableAssignmentsBatch(Map.of(masterId, List.of(assignment)));

        verify(bookingRepository, times(1)).findActiveTimeRangesByMasterIdsInRange(any(), any(), any());
    }

    // ── phase 766: the gate over a period of days ──

    private static BookableAssignmentDurationRow durationRow(int minutes) {
        BookableAssignmentDurationRow row = mock(BookableAssignmentDurationRow.class);
        when(row.getDurationOverrideMinutes()).thenReturn(null);
        when(row.getBaseDurationMinutes()).thenReturn(minutes);
        return row;
    }

    @Test
    @DisplayName("filterBookableDurationsBatch(rows, from, to) resolves the schedule and loads bookings for the period only")
    void should_loadOnlyThePeriod_when_periodGiven() {
        UUID masterId = UUID.randomUUID();
        BookableAssignmentDurationRow row = durationRow(30);
        LocalDate from = FILTER_TODAY.plusDays(10);
        LocalDate to = FILTER_TODAY.plusDays(14);
        doAnswer(invocation -> {
            BiFunction<UUID, List<EffectiveDayResponse>, Object> reducer = invocation.getArgument(4);
            return Map.of(masterId, reducer.apply(masterId,
                    List.of(templateDay(to, LocalTime.of(9, 0), LocalTime.of(17, 0)))));
        }).when(masterScheduleService).reduceEffectiveRangeBatch(any(), eq(from), eq(to), eq(4L), any());
        when(bookingRepository.findActiveTimeRangesByMasterIdsInRange(any(), any(), any()))
                .thenReturn(List.of());
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(true);

        Map<UUID, List<BookableAssignmentDurationRow>> bookable = slotCalculationService
                .filterBookableDurationsBatch(Map.of(masterId, List.of(row)), from, to);

        assertThat(bookable.get(masterId)).containsExactly(row);
        ZoneId kyiv = ZoneId.of("Europe/Kyiv");
        verify(bookingRepository).findActiveTimeRangesByMasterIdsInRange(
                aryEq(new UUID[] {masterId}),
                eq(from.atStartOfDay(kyiv).toOffsetDateTime()),
                eq(to.plusDays(1).atStartOfDay(kyiv).toOffsetDateTime()));
        verify(bookingRepository, times(1)).findActiveTimeRangesByMasterIdsInRange(any(), any(), any());
    }

    @Test
    @DisplayName("a booking and a note that began before the period count as taken inside it")
    void should_countOccupancyBegunBeforeThePeriod_when_periodGiven() {
        UUID masterId = UUID.randomUUID();
        BookableAssignmentDurationRow row = durationRow(30);
        ZoneId kyiv = ZoneId.of("Europe/Kyiv");
        LocalDate from = FILTER_TODAY.plusDays(10);
        Instant begun = from.minusDays(3).atTime(12, 0).atZone(kyiv).toInstant();
        Instant bookingEnd = from.atTime(11, 0).atZone(kyiv).toInstant();
        Instant noteEnd = from.atTime(13, 0).atZone(kyiv).toInstant();
        BookingMasterTimeRanges booking = bookingRow(masterId, begun, bookingEnd);
        com.beautica.master.timeblock.repository.TimeBlockMasterRange note =
                mock(com.beautica.master.timeblock.repository.TimeBlockMasterRange.class);
        when(note.getMasterId()).thenReturn(masterId);
        when(note.getStartsAt()).thenReturn(begun);
        when(note.getEndsAt()).thenReturn(noteEnd);
        when(bookingRepository.findActiveTimeRangesByMasterIdsInRange(any(), any(), any()))
                .thenReturn(List.of(booking));
        when(timeBlockRepository.findRangesOverlappingForMasters(any(), any(), any()))
                .thenReturn(List.of(note));
        doAnswer(invocation -> {
            BiFunction<UUID, List<EffectiveDayResponse>, Object> reducer = invocation.getArgument(4);
            return Map.of(masterId, reducer.apply(masterId,
                    List.of(templateDay(from, LocalTime.of(9, 0), LocalTime.of(17, 0)))));
        }).when(masterScheduleService).reduceEffectiveRangeBatch(any(), eq(from), eq(from), eq(0L), any());
        List<com.beautica.common.util.TimeSlotCalculator.TimeRange> seen = new java.util.ArrayList<>();
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    seen.addAll(inv.getArgument(5));
                    return false;
                });

        slotCalculationService.filterBookableDurationsBatch(Map.of(masterId, List.of(row)), from, from);

        Instant dayStart = from.atStartOfDay(kyiv).toInstant();
        assertThat(seen)
                .as("the booking (whole) and the note (clipped to the period's day)")
                .containsExactlyInAnyOrder(
                        new com.beautica.common.util.TimeSlotCalculator.TimeRange(begun, bookingEnd),
                        new com.beautica.common.util.TimeSlotCalculator.TimeRange(dayStart, noteEnd));
    }

    // ── phase 766 D7: bounds of the period ──

    private Map<UUID, List<BookableAssignmentDurationRow>> gatePeriod(UUID masterId, LocalDate from, LocalDate to) {
        return slotCalculationService.filterBookableDurationsBatch(
                Map.of(masterId, List.of(mock(BookableAssignmentDurationRow.class))), from, to);
    }

    @Test
    @DisplayName("a period of 32 days is rejected before any query")
    void should_reject_when_periodOver31Days() {
        LocalDate from = FILTER_TODAY.plusDays(1);

        assertThatThrownBy(() -> gatePeriod(UUID.randomUUID(), from, from.plusDays(31)))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(bookingRepository, timeBlockRepository, masterScheduleService);
    }

    @Test
    @DisplayName("a period of exactly 31 days, both ends included, is computed")
    void should_accept_when_periodIs31Days() {
        UUID masterId = UUID.randomUUID();
        LocalDate from = FILTER_TODAY.plusDays(1);

        gatePeriod(masterId, from, from.plusDays(SlotCalculationService.MAX_PERIOD_DAYS - 1L));

        verify(masterScheduleService).reduceEffectiveRangeBatch(
                eq(List.of(masterId)), eq(from), eq(from.plusDays(30)), eq(30L), any());
    }

    @Test
    @DisplayName("a period ending one day after the booking horizon is rejected before any query")
    void should_reject_when_periodEndsAfterHorizon() {
        LocalDate to = FILTER_HORIZON.plusDays(1);

        assertThatThrownBy(() -> gatePeriod(UUID.randomUUID(), to.minusDays(5), to))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(bookingRepository, timeBlockRepository, masterScheduleService);
    }

    @Test
    @DisplayName("a period ending exactly on the booking horizon is computed")
    void should_accept_when_periodEndsOnHorizon() {
        UUID masterId = UUID.randomUUID();

        gatePeriod(masterId, FILTER_HORIZON.minusDays(5), FILTER_HORIZON);

        verify(masterScheduleService).reduceEffectiveRangeBatch(
                eq(List.of(masterId)), eq(FILTER_HORIZON.minusDays(5)), eq(FILTER_HORIZON), eq(5L), any());
    }

    @Test
    @DisplayName("a period that began yesterday is not rejected (midnight passed between request and computation)")
    void should_notReject_when_periodBeganYesterday() {
        UUID masterId = UUID.randomUUID();
        LocalDate yesterday = FILTER_TODAY.minusDays(1);

        gatePeriod(masterId, yesterday, FILTER_TODAY);

        verify(masterScheduleService).reduceEffectiveRangeBatch(
                eq(List.of(masterId)), eq(yesterday), eq(FILTER_TODAY), eq(1L), any());
    }

    @Test
    @DisplayName("the undated gate walks the whole horizon: the period bound never applies to it")
    void should_notApplyPeriodBound_when_noPeriodGiven() {
        UUID masterId = UUID.randomUUID();

        slotCalculationService.filterBookableDurationsBatch(
                Map.of(masterId, List.of(mock(BookableAssignmentDurationRow.class))));

        verify(masterScheduleService).reduceEffectiveRangeBatch(
                eq(List.of(masterId)), eq(FILTER_TODAY), eq(FILTER_HORIZON), eq(730L), any());
    }

    /** One {@link BookingMasterTimeRanges} row holding a single booking, as microseconds since the epoch. */
    private static BookingMasterTimeRanges bookingRow(UUID masterId, Instant start, Instant end) {
        BookingMasterTimeRanges row = mock(BookingMasterTimeRanges.class);
        when(row.getMasterId()).thenReturn(masterId);
        when(row.getStarts()).thenReturn(new Long[] {ChronoUnit.MICROS.between(Instant.EPOCH, start)});
        when(row.getEnds()).thenReturn(new Long[] {ChronoUnit.MICROS.between(Instant.EPOCH, end)});
        return row;
    }

    // ── B523 perf fix: exact early exit on the span bound ──

    /** 09:00–11:00 = a 2 h longest window; the bound adds the 1 h DST slack. */
    private static final Duration TWO_HOUR_WINDOW_BOUND = Duration.ofHours(2).plus(Duration.ofHours(1));

    /**
     * A day list carrying the {@link SpanBoundedDays} capability, as the real lazily folding view
     * does, counting every day read so a test can prove the walk never started.
     */
    private static final class CountingBoundedDays extends java.util.AbstractList<EffectiveDayResponse>
            implements SpanBoundedDays {

        private final List<EffectiveDayResponse> days;
        private final Duration bound;
        private int reads;

        private CountingBoundedDays(List<EffectiveDayResponse> days, Duration bound) {
            this.days = days;
            this.bound = bound;
        }

        @Override
        public EffectiveDayResponse get(int index) {
            reads++;
            return days.get(index);
        }

        @Override
        public int size() {
            return days.size();
        }

        @Override
        public Duration longestPossibleSpan() {
            return bound;
        }
    }

    private CountingBoundedDays stubBoundedTwoHourDay(UUID masterId) {
        CountingBoundedDays days = new CountingBoundedDays(
                List.of(templateDay(FILTER_TODAY.plusDays(1), LocalTime.of(9, 0), LocalTime.of(11, 0))),
                TWO_HOUR_WINDOW_BOUND);
        stubReduceEffectiveRangeBatch(Map.of(masterId, days));
        when(bookingRepository.findActiveTimeRangesByMasterIdsInRange(
                aryEq(new UUID[] {masterId}), any(), any()))
                .thenReturn(List.of());
        return days;
    }

    @Test
    @DisplayName("filterBookableAssignmentsBatch skips the walk when even the shortest duration exceeds every window")
    void should_skipWithoutWalking_when_shortestDurationExceedsTheLongestPossibleWindow() {
        UUID masterId = UUID.randomUUID();
        // 181 and 300 minutes: both longer than the 2 h window plus the 1 h slack.
        MasterServiceAssignment justOver = activeAssignment(masterId, 181, 0);
        MasterServiceAssignment farOver = activeAssignment(masterId, 300, 0);
        CountingBoundedDays days = stubBoundedTwoHourDay(masterId);

        Map<UUID, List<MasterServiceAssignment>> bookable = slotCalculationService
                .filterBookableAssignmentsBatch(Map.of(masterId, List.of(justOver, farOver)));

        assertThat(bookable.get(masterId))
                .as("no service can fit a day whose longest span is below the duration")
                .isEmpty();
        assertThat(days.reads)
                .as("the early exit is exact: not one day of the horizon was read (folded)")
                .isZero();
        verifyNoInteractions(timeSlotCalculator);
    }

    @Test
    @DisplayName("filterBookableAssignmentsBatch still walks a duration that only fits within the DST slack")
    void should_walkTheDays_when_shortestDurationFitsWithinTheDstSlack() {
        UUID masterId = UUID.randomUUID();
        // 180 minutes: longer than the 2 h window itself, but equal to the bound (window + 1 h slack),
        // so the bound must NOT skip it — only the real walk may decide.
        MasterServiceAssignment withinSlack = activeAssignment(masterId, 180, 0);
        CountingBoundedDays days = stubBoundedTwoHourDay(masterId);
        when(timeSlotCalculator.hasAvailableSlot(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(true);

        Map<UUID, List<MasterServiceAssignment>> bookable = slotCalculationService
                .filterBookableAssignmentsBatch(Map.of(masterId, List.of(withinSlack)));

        assertThat(bookable.get(masterId))
                .as("a duration within the bound is decided by the walk, which here finds a slot")
                .containsExactly(withinSlack);
        assertThat(days.reads)
                .as("the walk ran: the day was read")
                .isPositive();
        verify(timeSlotCalculator).hasAvailableSlot(
                any(), any(), any(), eq(Duration.ofMinutes(180)), any(), any(), any());
    }

    /** Active assignment with a caller-chosen id, so multiple chained ids can be stubbed distinctly. */
    private static MasterServiceAssignment assignment(
            UUID masterId, UUID serviceId, int baseMinutes, int bufferMinutes) {
        Master master = Master.builder().id(masterId).isActive(true).build();
        ServiceDefinition sd = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .baseDurationMinutes(baseMinutes)
                .bufferMinutesAfter(bufferMinutes)
                .isActive(true)
                .build();
        return MasterServiceAssignment.builder()
                .id(serviceId)
                .serviceDefinition(sd)
                .master(master)
                .isActive(true)
                .build();
    }
}
