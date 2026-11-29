package com.beautica.booking.service;

import com.beautica.booking.dto.StatusUpdateRequest;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.enums.CancellationReason;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.booking.repository.OverrideConflictCandidate;
import com.beautica.common.TimeZones;
import com.beautica.common.cache.MasterCachePrefixEvictor;
import com.beautica.common.exception.BusinessException;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.dto.ExtraHoursConflictQueryRequest;
import com.beautica.master.dto.ExtraHoursDto;
import com.beautica.master.dto.ExtraHoursRequest;
import com.beautica.master.dto.OverrideConflictPreviewResponse;
import com.beautica.master.dto.ScheduleOverrideRequest;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.ScheduleExceptionKind;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.master.service.ExtraHoursMerger.AvailableDay;
import com.beautica.master.service.MasterScheduleService;
import com.beautica.master.service.ScheduleDateMath;
import com.beautica.master.service.ScheduleExtraHoursService;
import com.beautica.master.service.ScheduleExtraHoursService.ExtraHoursChange;
import com.beautica.notification.inapp.service.InAppNotificationService;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B561/B562 — the extra-hours legs of {@link ScheduleOverrideConflictService}: bookings inside extras are not
 * stranded by a CUSTOM_HOURS write (SCH-47), a DAY_OFF write counts them stranded and deletes the extras in the
 * same write (D7), and the extras PUT/DELETE run the same guarded write (SCH-44). Every collaborator is mocked.
 */
@DisplayName("ScheduleOverrideConflictService — extra hours (B561/B562)")
class ScheduleOverrideConflictServiceExtraHoursTest {

    private static final LocalDate DATE = LocalDate.of(2026, 8, 10);
    private static final UUID MASTER_ID = UUID.randomUUID();
    private static final UUID ACTOR_ID = UUID.randomUUID();

    private BookingRepository bookingRepository;
    private BookingService bookingService;
    private MasterScheduleService masterScheduleService;
    private ScheduleExtraHoursService extraHoursService;
    private ScheduleOverrideConflictService service;
    private ScheduleDateMath dateMath;
    private Bucket budget;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        bookingRepository = mock(BookingRepository.class);
        bookingService = mock(BookingService.class);
        masterScheduleService = mock(MasterScheduleService.class);
        extraHoursService = mock(ScheduleExtraHoursService.class);
        LoadingCache<String, Bucket> buckets = mock(LoadingCache.class);
        Bucket bucket = mock(Bucket.class);
        when(buckets.get(any())).thenReturn(bucket);
        when(bucket.tryConsume(anyLong())).thenReturn(true);
        when(bookingService.declineBookingForBatch(any(), any(), any())).thenReturn(mock(Booking.class));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(any())).thenReturn(1);
        dateMath = mock(ScheduleDateMath.class);
        when(dateMath.isEditable(any())).thenReturn(true);
        budget = bucket;
        Clock clock = Clock.fixed(Instant.parse("2026-08-01T00:00:00Z"), ZoneOffset.UTC);
        service = new ScheduleOverrideConflictService(
                bookingRepository, bookingService, mock(AppointmentTransitionService.class), masterScheduleService,
                mock(InAppNotificationService.class), mock(MasterCachePrefixEvictor.class),
                dateMath, clock, buckets, extraHoursService);
    }

    private static OffsetDateTime kyiv(LocalTime time) {
        return DATE.atTime(time).atZone(TimeZones.KYIV).toOffsetDateTime();
    }

    private static WorkIntervalDto w(int fromH, int fromM, int toH, int toM) {
        return new WorkIntervalDto(LocalTime.of(fromH, fromM), LocalTime.of(toH, toM));
    }

    private static OverrideConflictCandidate booking(UUID id, LocalTime start, LocalTime end) {
        return new OverrideConflictCandidate(id, null, kyiv(start), kyiv(end), "Olena", "Kovalenko", null, null,
                "Manicure");
    }

    private void bookingsAre(OverrideConflictCandidate... candidates) {
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(candidates));
    }

    private static final com.beautica.master.entity.ScheduleExtraHours STORED =
            org.mockito.Mockito.mock(com.beautica.master.entity.ScheduleExtraHours.class);

    private void extrasOnTheDateAre(WorkIntervalDto... windows) {
        when(extraHoursService.findExtras(MASTER_ID, DATE))
                .thenReturn(Optional.of(new ExtraHoursDto(WeekdayMode.INTERVAL, List.of(windows), List.of())));
        when(extraHoursService.findStoredExtras(MASTER_ID, DATE)).thenReturn(Optional.of(STORED));
    }

    private static ScheduleOverrideRequest customHours(boolean cancelOverlapping, WorkIntervalDto... windows) {
        return new ScheduleOverrideRequest(DATE, ScheduleExceptionKind.CUSTOM_HOURS, WeekdayMode.INTERVAL,
                List.of(windows), null, cancelOverlapping);
    }

    private static ScheduleOverrideRequest dayOff(boolean cancelOverlapping) {
        return new ScheduleOverrideRequest(DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL,
                List.of(), null, cancelOverlapping);
    }

    // ---- override write (SCH-47) --------------------------------------------------------

    @Test
    @DisplayName("should not strand booking when custom hours write leaves it inside extras")
    void should_notStrandBooking_when_customHoursWriteLeavesItInsideExtras() {
        extrasOnTheDateAre(w(18, 0, 19, 30));
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(18, 30), LocalTime.of(19, 0)));

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, customHours(false, w(9, 0, 12, 0)));

        verify(masterScheduleService).upsertOverride(eq(ACTOR_ID), eq(MASTER_ID), any());
        verify(bookingService, never()).declineBookingForBatch(any(), any(), any());
    }

    @Test
    @DisplayName("should strand booking when it is inside neither the override nor the extras")
    void should_strandBooking_when_itIsInsideNeitherTheOverrideNorTheExtras() {
        extrasOnTheDateAre(w(18, 0, 19, 30));
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(14, 0), LocalTime.of(15, 0)));

        assertThatThrownBy(() -> service.applyOverrideWithConflictHandling(
                ACTOR_ID, MASTER_ID, customHours(false, w(9, 0, 12, 0))))
                .isInstanceOf(BusinessException.class);
        verify(masterScheduleService, never()).upsertOverride(any(), any(), any());
    }

    @Test
    @DisplayName("should cover booking across the join when override window touches an extra window")
    void should_coverBookingAcrossTheJoin_when_overrideWindowTouchesAnExtraWindow() {
        extrasOnTheDateAre(w(12, 0, 14, 0));
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(11, 30), LocalTime.of(12, 30)));

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, customHours(false, w(9, 0, 12, 0)));

        verify(masterScheduleService).upsertOverride(eq(ACTOR_ID), eq(MASTER_ID), any());
    }

    @Test
    @DisplayName("should count booking inside extras stranded and delete extras when day off write is consented")
    void should_countBookingInsideExtrasStrandedAndDeleteExtras_when_dayOffWriteIsConsented() {
        UUID bookingId = UUID.randomUUID();
        bookingsAre(booking(bookingId, LocalTime.of(18, 30), LocalTime.of(19, 0)));
        extrasOnTheDateAre(w(18, 0, 19, 30));
        org.mockito.ArgumentCaptor<Runnable> hook = org.mockito.ArgumentCaptor.forClass(Runnable.class);

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, dayOff(true));

        InOrder order = inOrder(masterScheduleService, bookingService);
        order.verify(masterScheduleService).upsertOverride(eq(ACTOR_ID), eq(MASTER_ID), any(), hook.capture());
        order.verify(bookingService).declineBookingForBatch(eq(ACTOR_ID), eq(bookingId),
                eq(new StatusUpdateRequest(CancellationReason.PROVIDER_UNAVAILABLE, null)));
        hook.getValue().run();
        verify(extraHoursService).deleteExtraHoursWithinOverrideWrite(STORED);
        verify(extraHoursService, never()).deleteExtraHours(any(), any(), any());
    }

    @Test
    @DisplayName("should write the day off once with the extras removal as a hook inside its single capture")
    void should_writeTheDayOffOnce_withTheExtrasRemovalAsAHookInsideItsSingleCapture() {
        bookingsAre();
        extrasOnTheDateAre(w(18, 0, 19, 30));

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, dayOff(false));

        verify(masterScheduleService, org.mockito.Mockito.times(1)).upsertOverride(any(), any(), any(), any());
        verify(masterScheduleService, never()).upsertOverride(any(), any(), any());
        verify(extraHoursService, never()).deleteExtraHours(any(), any(), any());
    }

    @Test
    @DisplayName("should reject and keep extras when day off would strand a booking inside extras without consent")
    void should_rejectAndKeepExtras_when_dayOffWouldStrandABookingInsideExtrasWithoutConsent() {
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(18, 30), LocalTime.of(19, 0)));

        assertThatThrownBy(() -> service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, dayOff(false)))
                .isInstanceOf(BusinessException.class);

        verify(extraHoursService, never()).deleteExtraHours(any(), any(), any());
        verify(masterScheduleService, never()).upsertOverride(any(), any(), any());
    }

    @Test
    @DisplayName("should use the plain write when day off date has no extras")
    void should_useThePlainWrite_when_dayOffDateHasNoExtras() {
        bookingsAre();

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, dayOff(false));

        verify(masterScheduleService).upsertOverride(eq(ACTOR_ID), eq(MASTER_ID), any());
        verify(extraHoursService, never()).deleteExtraHoursWithinOverrideWrite(any());
    }

    @Test
    @DisplayName("should never touch extras when custom hours write is applied")
    void should_neverTouchExtras_when_customHoursWriteIsApplied() {
        bookingsAre();

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, customHours(false, w(9, 0, 12, 0)));

        verify(extraHoursService, never()).deleteExtraHours(any(), any(), any());
    }

    @Test
    @DisplayName("should judge each date against its own extras when previewing a custom hours range")
    void should_judgeEachDateAgainstItsOwnExtras_when_previewingACustomHoursRange() {
        when(extraHoursService.findExtrasInRange(MASTER_ID, DATE, DATE)).thenReturn(Map.of(DATE,
                new ExtraHoursDto(WeekdayMode.INTERVAL, List.of(w(18, 0, 19, 30)), List.of())));
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(18, 30), LocalTime.of(19, 0)));

        OverrideConflictPreviewResponse preview = service.previewConflicts(ACTOR_ID, MASTER_ID, DATE, DATE,
                ScheduleExceptionKind.CUSTOM_HOURS, WeekdayMode.INTERVAL, List.of(w(9, 0, 12, 0)), null);

        assertThat(preview.totalCount()).isZero();
    }

    @Test
    @DisplayName("should list booking inside extras when previewing a day off")
    void should_listBookingInsideExtras_when_previewingADayOff() {
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(18, 30), LocalTime.of(19, 0)));

        OverrideConflictPreviewResponse preview = service.previewConflicts(ACTOR_ID, MASTER_ID, DATE, DATE,
                ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, null, null);

        assertThat(preview.totalCount()).isEqualTo(1);
        verify(extraHoursService, never()).findExtrasInRange(any(), any(), any());
    }

    // ---- extras PUT / DELETE / preview (SCH-44) ------------------------------------------

    private static ExtraHoursChange shrink() {
        // current 09–20 (base 09–18 + extras 18–20), intended 09–19 (extras shrunk to 18–19).
        return new ExtraHoursChange(
                new AvailableDay(List.of(w(9, 0, 20, 0)), List.of()),
                new AvailableDay(List.of(w(9, 0, 19, 0)), List.of()));
    }

    private static ExtraHoursRequest replace(boolean cancelOverlapping) {
        return new ExtraHoursRequest(WeekdayMode.INTERVAL, List.of(w(18, 0, 19, 0)), null, cancelOverlapping);
    }

    private void planReplaceReturns(ExtraHoursChange change) {
        when(extraHoursService.planReplace(eq(MASTER_ID), eq(DATE), any(), any(), any()))
                .thenReturn(new ScheduleExtraHoursService.ReplacePlan(change,
                        new ExtraHoursDto(WeekdayMode.INTERVAL, List.of(), List.of()), Optional.empty()));
    }

    @Test
    @DisplayName("should reject replace when shrinking strands a booking and no consent")
    void should_rejectReplace_when_shrinkingStrandsABookingAndNoConsent() {
        planReplaceReturns(shrink());
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(19, 15), LocalTime.of(19, 45)));

        assertThatThrownBy(() -> service.applyExtraHoursReplaceWithConflictHandling(
                ACTOR_ID, MASTER_ID, DATE, replace(false)))
                .isInstanceOf(BusinessException.class);
        verify(extraHoursService, never()).replaceExtraHours(any(), any(), any(), any());
    }

    @Test
    @DisplayName("should replace and decline when shrinking strands a booking and consent given")
    void should_replaceAndDecline_when_shrinkingStrandsABookingAndConsentGiven() {
        planReplaceReturns(shrink());
        UUID bookingId = UUID.randomUUID();
        bookingsAre(booking(bookingId, LocalTime.of(19, 15), LocalTime.of(19, 45)));
        ExtraHoursRequest request = replace(true);

        service.applyExtraHoursReplaceWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, request);

        InOrder order = inOrder(extraHoursService, bookingService);
        order.verify(extraHoursService).replaceExtraHours(any(), eq(ACTOR_ID), eq(DATE), any());
        order.verify(bookingService).declineBookingForBatch(eq(ACTOR_ID), eq(bookingId),
                eq(new StatusUpdateRequest(CancellationReason.PROVIDER_UNAVAILABLE, null)));
    }

    @Test
    @DisplayName("should not block replace when the booking was already outside the current day")
    void should_notBlockReplace_when_theBookingWasAlreadyOutsideTheCurrentDay() {
        planReplaceReturns(shrink());
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(21, 0), LocalTime.of(22, 0)));

        service.applyExtraHoursReplaceWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, replace(false));

        verify(extraHoursService).replaceExtraHours(any(), eq(ACTOR_ID), eq(DATE), any());
    }

    @Test
    @DisplayName("should not strand anything when replace only adds hours")
    void should_notStrandAnything_when_replaceOnlyAddsHours() {
        planReplaceReturns(new ExtraHoursChange(
                new AvailableDay(List.of(w(9, 0, 18, 0)), List.of()),
                new AvailableDay(List.of(w(9, 0, 20, 0)), List.of())));
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(10, 0), LocalTime.of(11, 0)));

        service.applyExtraHoursReplaceWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, replace(false));

        verify(bookingService, never()).declineBookingForBatch(any(), any(), any());
    }

    @Test
    @DisplayName("should reject even with consent when more than the abuse cap would be declined")
    void should_rejectEvenWithConsent_when_moreThanTheAbuseCapWouldBeDeclined() {
        planReplaceReturns(shrink());
        OverrideConflictCandidate[] many = IntStream.range(0, ScheduleOverrideConflictService.MAX_CONFLICTS_PER_WRITE + 1)
                .mapToObj(i -> booking(UUID.randomUUID(),
                        LocalTime.of(19, 0).plusSeconds(i), LocalTime.of(19, 0).plusSeconds(i + 1L)))
                .toArray(OverrideConflictCandidate[]::new);
        bookingsAre(many);

        assertThatThrownBy(() -> service.applyExtraHoursReplaceWithConflictHandling(
                ACTOR_ID, MASTER_ID, DATE, replace(true)))
                .isInstanceOf(BusinessException.class);
        verify(extraHoursService, never()).replaceExtraHours(any(), any(), any(), any());
    }

    @Test
    @DisplayName("should decline stranded bookings when deleting extras with consent")
    void should_declineStrandedBookings_when_deletingExtrasWithConsent() {
        UUID bookingId = UUID.randomUUID();
        when(extraHoursService.planChange(MASTER_ID, DATE, null)).thenReturn(new ExtraHoursChange(
                new AvailableDay(List.of(w(9, 0, 20, 0)), List.of()),
                new AvailableDay(List.of(w(9, 0, 18, 0)), List.of())));
        bookingsAre(booking(bookingId, LocalTime.of(18, 30), LocalTime.of(19, 0)));

        service.applyExtraHoursDeleteWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, true);

        verify(extraHoursService).deleteExtraHours(ACTOR_ID, MASTER_ID, DATE);
        verify(bookingService).declineBookingForBatch(eq(ACTOR_ID), eq(bookingId), any());
    }

    @Test
    @DisplayName("should reject delete when it strands a booking and no consent")
    void should_rejectDelete_when_itStrandsABookingAndNoConsent() {
        when(extraHoursService.planChange(MASTER_ID, DATE, null)).thenReturn(new ExtraHoursChange(
                new AvailableDay(List.of(w(9, 0, 20, 0)), List.of()),
                new AvailableDay(List.of(w(9, 0, 18, 0)), List.of())));
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(18, 30), LocalTime.of(19, 0)));

        assertThatThrownBy(() -> service.applyExtraHoursDeleteWithConflictHandling(
                ACTOR_ID, MASTER_ID, DATE, false))
                .isInstanceOf(BusinessException.class);
        verify(extraHoursService, never()).deleteExtraHours(any(), any(), any());
    }

    @Test
    @DisplayName("should answer400 before any lock scan or budget when deleting extras of a past date")
    void should_answer400BeforeAnyLockScanOrBudget_when_deletingExtrasOfAPastDate() {
        when(dateMath.isEditable(DATE)).thenReturn(false);

        assertThatThrownBy(() -> service.applyExtraHoursDeleteWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, true))
                .isInstanceOf(BusinessException.class);

        verify(bookingRepository, never()).acquireAdvisoryLockWithTimeout(any());
        verify(bookingRepository, never())
                .findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any());
        verify(budget, never()).tryConsume(anyLong());
    }

    @Test
    @DisplayName("should bound the date when previewing extras conflicts")
    void should_boundTheDate_when_previewingExtrasConflicts() {
        org.mockito.Mockito.doThrow(new BusinessException("range"))
                .when(dateMath).assertExpandable(DATE, DATE);

        assertThatThrownBy(() -> service.previewExtraHoursConflicts(ACTOR_ID, MASTER_ID,
                new ExtraHoursConflictQueryRequest(DATE, null, null, null)))
                .isInstanceOf(BusinessException.class);
        verify(bookingRepository, never())
                .findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any());
    }

    @Test
    @DisplayName("should take the master lock after authority when adding")
    void should_takeTheMasterLockAfterAuthority_when_adding() {
        AddExtraHoursRequest request = new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(w(10, 0, 11, 0)), null);

        service.addExtraHoursUnderLock(ACTOR_ID, MASTER_ID, DATE, request);

        InOrder order = inOrder(masterScheduleService, bookingRepository, extraHoursService);
        order.verify(masterScheduleService).requireScheduleManagementAuthority(ACTOR_ID, MASTER_ID);
        order.verify(bookingRepository).acquireAdvisoryLockWithTimeout(MASTER_ID);
        order.verify(extraHoursService).addExtraHours(ACTOR_ID, MASTER_ID, DATE, request);
    }

    @Test
    @DisplayName("should be idempotent no op when deleting date without extras")
    void should_beIdempotentNoOp_when_deletingDateWithoutExtras() {
        AvailableDay base = new AvailableDay(List.of(w(9, 0, 18, 0)), List.of());
        when(extraHoursService.planChange(MASTER_ID, DATE, null)).thenReturn(new ExtraHoursChange(base, base));
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(20, 0), LocalTime.of(21, 0)));

        service.applyExtraHoursDeleteWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, false);

        verify(extraHoursService).deleteExtraHours(ACTOR_ID, MASTER_ID, DATE);
        verify(bookingService, never()).declineBookingForBatch(any(), any(), any());
    }

    @Test
    @DisplayName("should list stranded bookings without writing when previewing extras removal")
    void should_listStrandedBookingsWithoutWriting_when_previewingExtrasRemoval() {
        when(extraHoursService.planChange(eq(MASTER_ID), eq(DATE), any())).thenReturn(new ExtraHoursChange(
                new AvailableDay(List.of(w(9, 0, 20, 0)), List.of()),
                new AvailableDay(List.of(w(9, 0, 18, 0)), List.of())));
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(18, 30), LocalTime.of(19, 0)),
                booking(UUID.randomUUID(), LocalTime.of(10, 0), LocalTime.of(11, 0)));

        OverrideConflictPreviewResponse preview = service.previewExtraHoursConflicts(ACTOR_ID, MASTER_ID,
                new ExtraHoursConflictQueryRequest(DATE, null, null, null));

        assertThat(preview.totalCount()).isEqualTo(1);
        verify(masterScheduleService).requireScheduleManagementAuthority(ACTOR_ID, MASTER_ID);
        verify(extraHoursService, never()).replaceExtraHours(any(), any(), any(), any());
        verify(extraHoursService, never()).deleteExtraHours(any(), any(), any());
    }

    // ---- B587: replaceExtraHours ----------------------------------------------------------

    private static ScheduleOverrideRequest customHoursReplacing(boolean cancelOverlapping, WorkIntervalDto... windows) {
        return new ScheduleOverrideRequest(DATE, ScheduleExceptionKind.CUSTOM_HOURS, WeekdayMode.INTERVAL,
                List.of(windows), null, cancelOverlapping, null, null, true);
    }

    @Test
    @DisplayName("should judge against edited hours alone and pass the extras-delete hook once when flag true")
    void should_judgeAgainstEditedHoursAlone_andPassHookOnce_when_replaceExtraHoursTrue() {
        UUID outside = UUID.randomUUID();
        extrasOnTheDateAre(w(18, 0, 20, 0));
        bookingsAre(booking(outside, LocalTime.of(10, 0), LocalTime.of(11, 0)),
                booking(UUID.randomUUID(), LocalTime.of(19, 0), LocalTime.of(19, 30)));
        org.mockito.ArgumentCaptor<Runnable> hook = org.mockito.ArgumentCaptor.forClass(Runnable.class);

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, customHoursReplacing(true, w(12, 0, 20, 0)));

        verify(bookingService, org.mockito.Mockito.times(1)).declineBookingForBatch(eq(ACTOR_ID), eq(outside), any());
        verify(masterScheduleService, org.mockito.Mockito.times(1))
                .upsertOverride(eq(ACTOR_ID), eq(MASTER_ID), any(), hook.capture());
        hook.getValue().run();
        verify(extraHoursService).deleteExtraHoursWithinOverrideWrite(STORED);
    }

    @Test
    @DisplayName("should strand a booking in former extra time outside the edited hours when flag true")
    void should_strandBookingInFormerExtraTime_when_replaceExtraHoursTrueAndOutsideEditedHours() {
        extrasOnTheDateAre(w(18, 0, 20, 0));
        bookingsAre(booking(UUID.randomUUID(), LocalTime.of(19, 0), LocalTime.of(19, 30)));

        assertThatThrownBy(() -> service.applyOverrideWithConflictHandling(
                ACTOR_ID, MASTER_ID, customHoursReplacing(false, w(9, 0, 12, 0))))
                .isInstanceOf(BusinessException.class);

        verify(masterScheduleService, never()).upsertOverride(any(), any(), any(), any());
        verify(extraHoursService, never()).deleteExtraHoursWithinOverrideWrite(any());
    }

    @Test
    @DisplayName("should use the plain write when flag true but the date has no extras")
    void should_useThePlainWrite_when_replaceExtraHoursTrueAndNoExtras() {
        bookingsAre();

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, customHoursReplacing(false, w(9, 0, 12, 0)));

        verify(masterScheduleService).upsertOverride(eq(ACTOR_ID), eq(MASTER_ID), any());
        verify(masterScheduleService, never()).upsertOverride(any(), any(), any(), any());
    }

    @Test
    @DisplayName("should behave as a plain day off when flag true on a day off")
    void should_behaveAsPlainDayOff_when_replaceExtraHoursTrueOnDayOff() {
        bookingsAre();
        extrasOnTheDateAre(w(18, 0, 19, 30));
        ScheduleOverrideRequest request = new ScheduleOverrideRequest(DATE, ScheduleExceptionKind.DAY_OFF,
                WeekdayMode.INTERVAL, List.of(), null, false, null, null, true);

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request);

        verify(masterScheduleService, org.mockito.Mockito.times(1)).upsertOverride(any(), any(), any(), any());
        verify(masterScheduleService, never()).upsertOverride(any(), any(), any());
    }

    @Test
    @DisplayName("should not look up extras when previewing with flag true")
    void should_notLookUpExtras_when_previewingWithReplaceExtraHoursTrue() {
        UUID outsideEdited = UUID.randomUUID();
        bookingsAre(booking(outsideEdited, LocalTime.of(10, 0), LocalTime.of(11, 0)),
                booking(UUID.randomUUID(), LocalTime.of(19, 0), LocalTime.of(19, 30)));

        OverrideConflictPreviewResponse preview = service.previewConflicts(ACTOR_ID, MASTER_ID, DATE, DATE,
                ScheduleExceptionKind.CUSTOM_HOURS, WeekdayMode.INTERVAL, List.of(w(12, 0, 20, 0)), null, true);

        assertThat(preview.totalCount()).isEqualTo(1);
        assertThat(preview.conflicts().get(0).bookingId()).isEqualTo(outsideEdited);
        verify(extraHoursService, never()).findExtrasInRange(any(), any(), any());
    }

    @Test
    @DisplayName("should still merge extras when previewing with flag false")
    void should_stillMergeExtras_when_previewingWithReplaceExtraHoursFalse() {
        when(extraHoursService.findExtrasInRange(any(), any(), any())).thenReturn(Map.of());
        bookingsAre();

        service.previewConflicts(ACTOR_ID, MASTER_ID, DATE, DATE,
                ScheduleExceptionKind.CUSTOM_HOURS, WeekdayMode.INTERVAL, List.of(w(12, 0, 20, 0)), null);

        verify(extraHoursService).findExtrasInRange(MASTER_ID, DATE, DATE);
    }
}
