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
import com.beautica.common.exception.ForbiddenException;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.EffectiveDaySource;
import com.beautica.master.dto.ExtraHoursDto;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.dto.OverrideConflictPreviewResponse;
import com.beautica.master.dto.OverrideConflictResponse;
import com.beautica.master.dto.ScheduleOverrideRequest;
import com.beautica.master.dto.ScheduleOverrideResponse;
import com.beautica.master.entity.ScheduleExceptionKind;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.common.exception.ScheduleOverrideDeclineBudgetExceededException;
import com.beautica.config.RateLimitConfig;
import com.beautica.master.service.MasterScheduleService;
import com.beautica.master.service.ScheduleExtraHoursService;
import com.beautica.master.service.ScheduleDateMath;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.inapp.service.InAppNotificationService;
import com.beautica.notification.inapp.service.InAppNotificationService.BookingEventTarget;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests (Mockito) for {@link ScheduleOverrideConflictService} — the 2026-07-26 "schedule
 * override over existing bookings" orchestrator. Every collaborator is mocked; the calculator
 * itself ({@link com.beautica.master.service.ScheduleConflictCalculator}) is exercised directly by
 * its own test, not re-verified here.
 */
class ScheduleOverrideConflictServiceTest {

    private static final LocalDate DATE = LocalDate.of(2026, 8, 10);
    private static final UUID MASTER_ID = UUID.randomUUID();
    private static final UUID ACTOR_ID = UUID.randomUUID();

    private BookingRepository bookingRepository;
    private BookingService bookingService;
    private AppointmentTransitionService appointmentTransitionService;
    private MasterScheduleService masterScheduleService;
    private InAppNotificationService inAppNotificationService;
    private ScheduleExtraHoursService extraHoursService;
    private MasterCachePrefixEvictor cachePrefixEvictor;
    private ScheduleDateMath dateMath;
    @SuppressWarnings("unchecked")
    private LoadingCache<String, Bucket> scheduleOverrideDeclineBudgetBuckets;
    private Bucket declineBudgetBucket;
    private ScheduleOverrideConflictService service;

    @BeforeEach
    void setUp() {
        bookingRepository = mock(BookingRepository.class);
        bookingService = mock(BookingService.class);
        appointmentTransitionService = mock(AppointmentTransitionService.class);
        masterScheduleService = mock(MasterScheduleService.class);
        inAppNotificationService = mock(InAppNotificationService.class);
        extraHoursService = mock(ScheduleExtraHoursService.class);
        // A real decline never returns null; tests that care about the declined entity stub their own.
        when(bookingService.declineBookingForBatch(any(), any(), any())).thenReturn(mock(Booking.class));
        cachePrefixEvictor = mock(MasterCachePrefixEvictor.class);
        dateMath = mock(ScheduleDateMath.class);
        scheduleOverrideDeclineBudgetBuckets = mock(LoadingCache.class);
        declineBudgetBucket = mock(Bucket.class);
        // Default: budget is never exhausted, so every existing test (none of which cares about the
        // aggregate budget) keeps passing unchanged — see the dedicated budget tests below for the
        // rejection path.
        when(scheduleOverrideDeclineBudgetBuckets.get(any())).thenReturn(declineBudgetBucket);
        when(declineBudgetBucket.tryConsume(anyLong())).thenReturn(true);
        // Fixed well before DATE so every candidate's startsAt >= now, regardless of clock re-zoning.
        Clock clock = Clock.fixed(Instant.parse("2026-08-01T00:00:00Z"), ZoneOffset.UTC);
        service = new ScheduleOverrideConflictService(
                bookingRepository, bookingService, appointmentTransitionService, masterScheduleService,
                inAppNotificationService, cachePrefixEvictor, dateMath, clock, scheduleOverrideDeclineBudgetBuckets,
                extraHoursService);
        // Every write-path test needs the advisory lock to succeed (finding 2) — a non-null return
        // means "acquired". Not relevant to the authorization-failure test below (the lock is never
        // even attempted once authz throws), so a lenient default here is safe.
        when(bookingRepository.acquireAdvisoryLockWithTimeout(any())).thenReturn(1);
    }

    private static OffsetDateTime kyiv(LocalDate date, LocalTime time) {
        return date.atTime(time).atZone(TimeZones.KYIV).toOffsetDateTime();
    }

    private static OverrideConflictCandidate standaloneCandidate(UUID bookingId, LocalTime start, LocalTime end) {
        return new OverrideConflictCandidate(
                bookingId, null, kyiv(DATE, start), kyiv(DATE, end),
                "Olena", "Kovalenko", null, null, "Manicure");
    }

    private static OverrideConflictCandidate appointmentChildCandidate(
            UUID bookingId, UUID appointmentId, LocalTime start, LocalTime end) {
        return new OverrideConflictCandidate(
                bookingId, appointmentId, kyiv(DATE, start), kyiv(DATE, end),
                null, null, "Ihor", "Petrenko", "Haircut");
    }

    // ── previewConflicts ───────────────────────────────────────────────────────

    @Test
    void should_returnEmptyList_when_noBookingsConflictWithIntendedOverride() {
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(standaloneCandidate(UUID.randomUUID(), LocalTime.of(10, 0), LocalTime.of(11, 0))));

        OverrideConflictPreviewResponse result = service.previewConflicts(
                ACTOR_ID, MASTER_ID, DATE, DATE, ScheduleExceptionKind.CUSTOM_HOURS, WeekdayMode.INTERVAL,
                List.of(new com.beautica.master.dto.WorkIntervalDto(LocalTime.of(9, 0), LocalTime.of(17, 0))),
                null);

        assertThat(result.conflicts()).isEmpty();
        assertThat(result.totalCount()).isZero();
        assertThat(result.truncated()).isFalse();
        verify(masterScheduleService).requireScheduleManagementAuthority(ACTOR_ID, MASTER_ID);
        verify(dateMath).assertExpandable(DATE, DATE);
    }

    @Test
    void should_returnConflict_when_dayOffOrphansAConfirmedBooking() {
        UUID bookingId = UUID.randomUUID();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(standaloneCandidate(bookingId, LocalTime.of(10, 0), LocalTime.of(11, 0))));

        OverrideConflictPreviewResponse result = service.previewConflicts(
                ACTOR_ID, MASTER_ID, DATE, DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, null, null);

        assertThat(result.conflicts()).hasSize(1);
        assertThat(result.totalCount()).isEqualTo(1);
        assertThat(result.truncated()).isFalse();
        OverrideConflictResponse conflict = result.conflicts().get(0);
        assertThat(conflict.bookingId()).isEqualTo(bookingId);
        assertThat(conflict.appointmentId()).isNull();
        assertThat(conflict.date()).isEqualTo(DATE);
        assertThat(conflict.clientDisplayName()).isEqualTo("Olena Kovalenko");
        assertThat(conflict.serviceName()).isEqualTo("Manicure");
    }

    @Test
    void should_useGuestName_when_conflictingBookingIsAppointmentChildWithNoRegisteredClient() {
        UUID bookingId = UUID.randomUUID();
        UUID appointmentId = UUID.randomUUID();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(appointmentChildCandidate(bookingId, appointmentId, LocalTime.of(9, 0), LocalTime.of(9, 30))));

        OverrideConflictPreviewResponse result = service.previewConflicts(
                ACTOR_ID, MASTER_ID, DATE, DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, null, null);

        assertThat(result.conflicts()).hasSize(1);
        assertThat(result.conflicts().get(0).appointmentId()).isEqualTo(appointmentId);
        assertThat(result.conflicts().get(0).clientDisplayName()).isEqualTo("Ihor Petrenko");
    }

    @Test
    void should_truncateAndFlag_when_conflictCountExceedsPreviewCap() {
        List<OverrideConflictCandidate> many = java.util.stream.IntStream.range(0, 501)
                .mapToObj(i -> standaloneCandidate(UUID.randomUUID(),
                        LocalTime.of(0, 0).plusMinutes(i), LocalTime.of(0, 1).plusMinutes(i)))
                .toList();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(many);

        OverrideConflictPreviewResponse result = service.previewConflicts(
                ACTOR_ID, MASTER_ID, DATE, DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, null, null);

        assertThat(result.totalCount())
                .as("the true count must always be reported, even past the cap")
                .isEqualTo(501);
        assertThat(result.conflicts())
                .as("the returned list must be capped at the service's result limit")
                .hasSize(500);
        assertThat(result.truncated()).isTrue();
    }

    @Test
    void should_throwForbidden_when_previewAuthorizationFails() {
        when(masterScheduleService.requireScheduleManagementAuthority(any(), any()))
                .thenThrow(new ForbiddenException("Access denied"));

        assertThatThrownBy(() -> service.previewConflicts(
                ACTOR_ID, MASTER_ID, DATE, DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, null, null))
                .isInstanceOf(ForbiddenException.class);

        verifyNoInteractions(bookingRepository, dateMath);
    }

    // ── applyOverrideWithConflictHandling ──────────────────────────────────────

    @Test
    void should_writeOverrideWithoutDeclining_when_noConflicts() {
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of());
        var request = new ScheduleOverrideRequest(DATE, ScheduleExceptionKind.DAY_OFF, List.of());
        var expected = new ScheduleOverrideResponse(DATE, ScheduleExceptionKind.DAY_OFF, List.of());
        when(masterScheduleService.upsertOverride(ACTOR_ID, MASTER_ID, request)).thenReturn(expected);

        ScheduleOverrideResponse response = service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request);

        assertThat(response).isSameAs(expected);
        verify(masterScheduleService).requireScheduleManagementAuthority(ACTOR_ID, MASTER_ID);
        verify(bookingRepository).acquireAdvisoryLockWithTimeout(MASTER_ID);
        verify(masterScheduleService).upsertOverride(ACTOR_ID, MASTER_ID, request);
        verifyNoInteractions(bookingService, appointmentTransitionService);
        verifyNoInteractions(cachePrefixEvictor);
    }

    @Test
    void should_throwConflict_when_conflictsExistAndCancelOverlappingIsFalse() {
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(standaloneCandidate(UUID.randomUUID(), LocalTime.of(10, 0), LocalTime.of(11, 0))));
        var request = new ScheduleOverrideRequest(DATE, ScheduleExceptionKind.DAY_OFF, List.of());

        assertThatThrownBy(() -> service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request))
                .isInstanceOf(BusinessException.class);

        verify(masterScheduleService, never()).upsertOverride(any(), any(), any());
        verifyNoInteractions(bookingService, appointmentTransitionService);
    }

    @Test
    void should_writeOverrideAndDeclineStandaloneBookingWithoutAnyNote_when_conflictsExistAndCancelOverlappingIsTrue() {
        // D2 REVISED (2026-07-26 product decision reversal): a master taking a day-off/pause gives
        // no reason at all — there is no providerComment field on ScheduleOverrideRequest anymore,
        // and the StatusUpdateRequest handed to declineBookingForBatch must always carry a null
        // comment, never whatever free text a caller might otherwise have supplied.
        UUID bookingId = UUID.randomUUID();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(standaloneCandidate(bookingId, LocalTime.of(10, 0), LocalTime.of(11, 0))));
        var request = new ScheduleOverrideRequest(
                DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, true);
        var expected = new ScheduleOverrideResponse(DATE, ScheduleExceptionKind.DAY_OFF, List.of());
        when(masterScheduleService.upsertOverride(ACTOR_ID, MASTER_ID, request)).thenReturn(expected);

        ScheduleOverrideResponse response = service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request);

        assertThat(response).isSameAs(expected);
        ArgumentCaptor<StatusUpdateRequest> captor = ArgumentCaptor.forClass(StatusUpdateRequest.class);
        verify(bookingService).declineBookingForBatch(eq(ACTOR_ID), eq(bookingId), captor.capture());
        assertThat(captor.getValue().cancellationReason()).isEqualTo(CancellationReason.PROVIDER_UNAVAILABLE);
        assertThat(captor.getValue().comment()).isNull();
        verify(bookingService, never()).declineBooking(any(), any(), any());
        verifyNoInteractions(appointmentTransitionService);
    }

    @Test
    void should_declineViaAppointmentTransitionService_when_conflictIsAnAppointmentChild() {
        UUID bookingId = UUID.randomUUID();
        UUID appointmentId = UUID.randomUUID();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(appointmentChildCandidate(bookingId, appointmentId, LocalTime.of(9, 0), LocalTime.of(9, 30))));
        var request = new ScheduleOverrideRequest(
                DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, true);
        when(masterScheduleService.upsertOverride(ACTOR_ID, MASTER_ID, request))
                .thenReturn(new ScheduleOverrideResponse(DATE, ScheduleExceptionKind.DAY_OFF, List.of()));

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request);

        ArgumentCaptor<AppointmentProviderNoteRequest> captor =
                ArgumentCaptor.forClass(AppointmentProviderNoteRequest.class);
        verify(appointmentTransitionService).declineAppointmentItems(
                eq(ACTOR_ID), eq(appointmentId), eq(List.of(bookingId)), captor.capture(), eq(false));
        assertThat(captor.getValue().providerComment()).isNull();
        verifyNoInteractions(bookingService);
    }

    @Test
    void should_groupSiblingConflicts_when_multipleConflictsShareSameAppointment() {
        // The O(K²) regression guard (perf finding 1): K=3 conflicting siblings of the SAME
        // appointment must be declined through exactly ONE declineAppointmentItems call carrying
        // all three booking ids, never three separate calls.
        UUID appointmentId = UUID.randomUUID();
        UUID booking1 = UUID.randomUUID();
        UUID booking2 = UUID.randomUUID();
        UUID booking3 = UUID.randomUUID();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(
                        appointmentChildCandidate(booking1, appointmentId, LocalTime.of(9, 0), LocalTime.of(9, 30)),
                        appointmentChildCandidate(booking2, appointmentId, LocalTime.of(9, 30), LocalTime.of(10, 0)),
                        appointmentChildCandidate(booking3, appointmentId, LocalTime.of(10, 0), LocalTime.of(10, 30))));
        var request = new ScheduleOverrideRequest(
                DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, true);
        when(masterScheduleService.upsertOverride(ACTOR_ID, MASTER_ID, request))
                .thenReturn(new ScheduleOverrideResponse(DATE, ScheduleExceptionKind.DAY_OFF, List.of()));

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request);

        verify(appointmentTransitionService, times(1)).declineAppointmentItems(
                eq(ACTOR_ID), eq(appointmentId), eq(List.of(booking1, booking2, booking3)), any(), eq(false));
    }

    // ── phase 474 — override declines notify like a provider decline (SCH-37 / NTF-40) ──────

    private static AppointmentTransitionService.VisitItemsDecline visitDecline(
            UUID appointmentId, boolean whole, Booking... declined) {
        return new AppointmentTransitionService.VisitItemsDecline(appointmentId, List.of(declined), whole);
    }

    @Test
    @DisplayName("phase 474 — standalone conflict — declined, then the provider-decline outbox rows + ONE bulk in-app "
            + "write with the booking-keyed target (never via declineBooking)")
    void should_enqueueProviderDeclineNotifications_when_standaloneBookingDeclinedByOverride() {
        UUID bookingId = UUID.randomUUID();
        Booking declined = mock(Booking.class);
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(standaloneCandidate(bookingId, LocalTime.of(10, 0), LocalTime.of(11, 0))));
        when(bookingService.declineBookingForBatch(eq(ACTOR_ID), eq(bookingId), any())).thenReturn(declined);
        var request = new ScheduleOverrideRequest(
                DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, true);

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request);

        InOrder inOrder = inOrder(bookingService, inAppNotificationService);
        inOrder.verify(bookingService).declineBookingForBatch(eq(ACTOR_ID), eq(bookingId), any());
        inOrder.verify(bookingService).enqueueProviderDeclineOutbox(declined, ACTOR_ID);
        inOrder.verify(inAppNotificationService).notifyBookingEventsBulk(
                InAppNotificationType.BOOKING_DECLINED, List.of(BookingEventTarget.forBooking(declined)), ACTOR_ID);
        verify(bookingService, never()).declineBooking(any(), any(), any());
        verify(bookingService, never()).enqueueProviderDeclineNotifications(any(), any());
    }

    @Test
    @DisplayName("phase 474 — two siblings of one visit — ONE visit outbox enqueue (D4) and its target in the bulk write")
    void should_enqueueOneVisitNotification_when_multipleSiblingsOfOneVisitDeclinedByOverride() {
        UUID appointmentId = UUID.randomUUID();
        UUID booking1 = UUID.randomUUID();
        UUID booking2 = UUID.randomUUID();
        Booking representative = mock(Booking.class);
        var decline = visitDecline(appointmentId, true, representative, mock(Booking.class));
        BookingEventTarget target = BookingEventTarget.forVisit(appointmentId, representative);
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(
                        appointmentChildCandidate(booking1, appointmentId, LocalTime.of(9, 0), LocalTime.of(9, 30)),
                        appointmentChildCandidate(booking2, appointmentId, LocalTime.of(9, 30), LocalTime.of(10, 0))));
        when(appointmentTransitionService.declineAppointmentItems(
                eq(ACTOR_ID), eq(appointmentId), eq(List.of(booking1, booking2)), any(), eq(false)))
                .thenReturn(decline);
        when(appointmentTransitionService.enqueueVisitItemsDeclineOutbox(decline, ACTOR_ID))
                .thenReturn(Optional.of(target));
        var request = new ScheduleOverrideRequest(
                DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, true);

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request);

        verify(appointmentTransitionService, times(1)).enqueueVisitItemsDeclineOutbox(decline, ACTOR_ID);
        verify(inAppNotificationService, times(1)).notifyBookingEventsBulk(
                InAppNotificationType.BOOKING_DECLINED, List.of(target), ACTOR_ID);
        verifyNoInteractions(bookingService);
    }

    @Test
    @DisplayName("phase 474 audit-fix — many visits — every decline, then every outbox enqueue, then exactly ONE bulk "
            + "in-app write carrying every target (statement count flat in the visit count)")
    void should_writeAllFeedRowsInOneBulkCallAfterEveryOutboxEnqueue_when_standaloneAndVisitConflictsMixed() {
        UUID standaloneId = UUID.randomUUID();
        UUID appointmentA = UUID.randomUUID();
        UUID appointmentB = UUID.randomUUID();
        UUID childA = UUID.randomUUID();
        UUID childB = UUID.randomUUID();
        Booking standalone = mock(Booking.class);
        Booking repA = mock(Booking.class);
        Booking repB = mock(Booking.class);
        var declineA = visitDecline(appointmentA, true, repA);
        var declineB = visitDecline(appointmentB, false, repB);
        BookingEventTarget targetA = BookingEventTarget.forVisit(appointmentA, repA);
        BookingEventTarget targetB = BookingEventTarget.forBooking(repB);
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(
                        standaloneCandidate(standaloneId, LocalTime.of(9, 0), LocalTime.of(10, 0)),
                        appointmentChildCandidate(childA, appointmentA, LocalTime.of(11, 0), LocalTime.of(12, 0)),
                        appointmentChildCandidate(childB, appointmentB, LocalTime.of(13, 0), LocalTime.of(14, 0))));
        when(bookingService.declineBookingForBatch(eq(ACTOR_ID), eq(standaloneId), any())).thenReturn(standalone);
        when(appointmentTransitionService.declineAppointmentItems(
                eq(ACTOR_ID), eq(appointmentA), eq(List.of(childA)), any(), eq(false))).thenReturn(declineA);
        when(appointmentTransitionService.declineAppointmentItems(
                eq(ACTOR_ID), eq(appointmentB), eq(List.of(childB)), any(), eq(false))).thenReturn(declineB);
        when(appointmentTransitionService.enqueueVisitItemsDeclineOutbox(declineA, ACTOR_ID))
                .thenReturn(Optional.of(targetA));
        when(appointmentTransitionService.enqueueVisitItemsDeclineOutbox(declineB, ACTOR_ID))
                .thenReturn(Optional.of(targetB));
        var request = new ScheduleOverrideRequest(
                DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, true);

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request);

        InOrder inOrder = inOrder(bookingService, appointmentTransitionService, inAppNotificationService);
        inOrder.verify(bookingService).declineBookingForBatch(eq(ACTOR_ID), eq(standaloneId), any());
        inOrder.verify(appointmentTransitionService).declineAppointmentItems(
                eq(ACTOR_ID), eq(appointmentA), eq(List.of(childA)), any(), eq(false));
        inOrder.verify(appointmentTransitionService).declineAppointmentItems(
                eq(ACTOR_ID), eq(appointmentB), eq(List.of(childB)), any(), eq(false));
        inOrder.verify(bookingService).enqueueProviderDeclineOutbox(standalone, ACTOR_ID);
        inOrder.verify(appointmentTransitionService).enqueueVisitItemsDeclineOutbox(declineA, ACTOR_ID);
        inOrder.verify(appointmentTransitionService).enqueueVisitItemsDeclineOutbox(declineB, ACTOR_ID);
        inOrder.verify(inAppNotificationService).notifyBookingEventsBulk(InAppNotificationType.BOOKING_DECLINED,
                List.of(BookingEventTarget.forBooking(standalone), targetA, targetB), ACTOR_ID);
        verify(inAppNotificationService, times(1)).notifyBookingEventsBulk(any(), any(), any());
    }

    @Test
    @DisplayName("phase 474 audit-fix — every visit target raced away — outbox step ran, no in-app write at all")
    void should_skipBulkInAppWrite_when_noVisitYieldsATarget() {
        UUID appointmentId = UUID.randomUUID();
        UUID childId = UUID.randomUUID();
        var decline = visitDecline(appointmentId, true);
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(
                        appointmentChildCandidate(childId, appointmentId, LocalTime.of(11, 0), LocalTime.of(12, 0))));
        when(appointmentTransitionService.declineAppointmentItems(
                eq(ACTOR_ID), eq(appointmentId), eq(List.of(childId)), any(), eq(false))).thenReturn(decline);
        when(appointmentTransitionService.enqueueVisitItemsDeclineOutbox(decline, ACTOR_ID)).thenReturn(Optional.empty());
        var request = new ScheduleOverrideRequest(
                DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, true);

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request);

        verifyNoInteractions(inAppNotificationService);
    }

    @Test
    @DisplayName("phase 474 — conflicts without cancelOverlapping — 409 and nothing enqueued")
    void should_enqueueNothing_when_conflictsExistAndCancelOverlappingIsFalse() {
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(standaloneCandidate(UUID.randomUUID(), LocalTime.of(10, 0), LocalTime.of(11, 0))));
        var request = new ScheduleOverrideRequest(DATE, ScheduleExceptionKind.DAY_OFF, List.of());

        assertThatThrownBy(() -> service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request))
                .isInstanceOf(BusinessException.class);

        verify(bookingService, never()).enqueueProviderDeclineOutbox(any(), any());
        verify(appointmentTransitionService, never()).enqueueVisitItemsDeclineOutbox(any(), any());
        verifyNoInteractions(inAppNotificationService);
    }

    @Test
    void should_notWriteOverride_when_authorizationFails() {
        var request = new ScheduleOverrideRequest(DATE, ScheduleExceptionKind.DAY_OFF, List.of());
        when(masterScheduleService.requireScheduleManagementAuthority(any(), any()))
                .thenThrow(new ForbiddenException("Access denied"));

        assertThatThrownBy(() -> service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request))
                .isInstanceOf(ForbiddenException.class);

        verifyNoInteractions(bookingRepository, bookingService, appointmentTransitionService);
        verify(masterScheduleService, never()).upsertOverride(any(), any(), any());
    }

    @Test
    void should_throwInternalServerError_when_advisoryLockAcquisitionFails() {
        when(bookingRepository.acquireAdvisoryLockWithTimeout(MASTER_ID)).thenReturn(null);
        var request = new ScheduleOverrideRequest(DATE, ScheduleExceptionKind.DAY_OFF, List.of());

        assertThatThrownBy(() -> service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request))
                .isInstanceOf(BusinessException.class);

        verify(bookingRepository, never()).findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any());
        verify(masterScheduleService, never()).upsertOverride(any(), any(), any());
    }

    @Test
    void should_rejectWithConflict_when_conflictCountExceedsAbuseCap() {
        List<OverrideConflictCandidate> tooMany = java.util.stream.IntStream.range(0, 101)
                .mapToObj(i -> standaloneCandidate(UUID.randomUUID(),
                        LocalTime.of(0, 0).plusMinutes(i), LocalTime.of(0, 1).plusMinutes(i)))
                .toList();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(tooMany);
        var request = new ScheduleOverrideRequest(
                DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, true);

        assertThatThrownBy(() -> service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request))
                .isInstanceOf(BusinessException.class);

        verify(masterScheduleService, never()).upsertOverride(any(), any(), any());
        verifyNoInteractions(bookingService, appointmentTransitionService);
    }

    // NOTE: this class used to have a "decline-rate-limiter" test section here, proving
    // ScheduleOverrideConflictService charged a proportional per-conflict token from
    // BookingDeclineRateLimiter (backend-security re-audit finding 1, ORIGINAL). That charge — and
    // BookingDeclineRateLimiter itself — was removed on 2026-07-26 (D6). Phase 474 reversed D6 (override
    // declines notify again, fixed copy, no note); the per-write cap and the budget below bound that. A DIFFERENT proportional charge was
    // reintroduced the same day by the 2026-07-26 re-audit (finding 1, MEDIUM — this class's own
    // dedicated scheduleOverrideDeclineBudgetBuckets, never the SMS-driven bookingDeclineBuckets):
    // the per-request (MAX_CONFLICTS_PER_WRITE=100) and per-minute (scheduleOverrideWriteCapacity=50)
    // caps are independent, so their PRODUCT is unbounded without an aggregate budget. See the
    // "aggregate decline budget" test section below, plus RateLimitConfigTest for the bucket-capacity
    // pin, and the real end-to-end coverage in MasterScheduleOverrideConflictIT.

    // ── aggregate decline budget (2026-07-26 re-audit, security finding 1) ───────

    @Test
    void should_consumeBudgetProportionalToConflictCount_when_conflictsExistAndCancelOverlappingIsTrue() {
        UUID bookingId = UUID.randomUUID();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(standaloneCandidate(bookingId, LocalTime.of(10, 0), LocalTime.of(11, 0))));
        var request = new ScheduleOverrideRequest(
                DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, true);
        when(masterScheduleService.upsertOverride(ACTOR_ID, MASTER_ID, request))
                .thenReturn(new ScheduleOverrideResponse(DATE, ScheduleExceptionKind.DAY_OFF, List.of()));

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request);

        verify(scheduleOverrideDeclineBudgetBuckets).get(ACTOR_ID.toString());
        verify(declineBudgetBucket).tryConsume(1L);
    }

    @Test
    void should_notTouchBudgetBucket_when_noConflicts() {
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of());
        var request = new ScheduleOverrideRequest(DATE, ScheduleExceptionKind.DAY_OFF, List.of());
        when(masterScheduleService.upsertOverride(ACTOR_ID, MASTER_ID, request))
                .thenReturn(new ScheduleOverrideResponse(DATE, ScheduleExceptionKind.DAY_OFF, List.of()));

        service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request);

        verifyNoInteractions(scheduleOverrideDeclineBudgetBuckets);
    }

    @Test
    void should_rejectWithBudgetExceededAndDeclineNothing_when_aggregateBudgetExhausted() {
        UUID bookingId = UUID.randomUUID();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(standaloneCandidate(bookingId, LocalTime.of(10, 0), LocalTime.of(11, 0))));
        when(declineBudgetBucket.tryConsume(anyLong())).thenReturn(false);
        var request = new ScheduleOverrideRequest(
                DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, true);

        assertThatThrownBy(() -> service.applyOverrideWithConflictHandling(ACTOR_ID, MASTER_ID, request))
                .isInstanceOf(ScheduleOverrideDeclineBudgetExceededException.class);

        // All-or-nothing: nothing mutated on rejection — same "before any decline executes" placement
        // as the MAX_CONFLICTS_PER_WRITE check.
        verify(masterScheduleService, never()).upsertOverride(any(), any(), any());
        verifyNoInteractions(bookingService, appointmentTransitionService, cachePrefixEvictor);
    }

    /**
     * The CRITICAL correctness invariant this whole feature depends on (security audit finding 1's
     * explicit callout): Bucket4j's {@code tryConsume(N)} can NEVER succeed when {@code N} exceeds the
     * bucket's own capacity, even fully refilled. An earlier version of this feature charged
     * proportionally against a capacity-10 bucket and thereby PERMANENTLY 429'd any override declining
     * 11+ bookings. This test pins {@code RateLimitConfig}'s real production default
     * ({@code scheduleOverrideDeclineBudgetCapacity}, currently 1500) directly against
     * {@link ScheduleOverrideConflictService#MAX_CONFLICTS_PER_WRITE} ({@code public} for exactly this
     * reason — see its javadoc) so the two constants cannot silently drift apart: a single maximal
     * legitimate request (declining exactly {@code MAX_CONFLICTS_PER_WRITE} bookings) against a FULL
     * bucket must always be satisfiable in one shot. {@code RateLimitConfig} additionally enforces this
     * invariant at boot via a {@code @PostConstruct} guard (see
     * {@code RateLimitConfig#validateScheduleOverrideDeclineBudgetCapacity} and
     * {@code RateLimitConfigTest#should_failStartup_when_declineBudgetCapacityDoesNotExceedMaxConflictsPerWrite})
     * — this test additionally pins the correct-configuration happy path against the bucket's actual
     * consumption behaviour, which the guard alone does not exercise.
     */
    @Test
    @DisplayName("should_allowSingleRequestDecliningMaxConflictsPerWrite_when_budgetBucketIsFull")
    void should_allowSingleRequestDecliningMaxConflictsPerWrite_when_budgetBucketIsFull() {
        RateLimitConfig rateLimitConfig = new RateLimitConfig();
        // Mirrors RateLimitConfigTest's convention: reflect in the production @Value default rather
        // than relying on Spring property binding, which does not run against a bare `new`.
        ReflectionTestUtils.setField(rateLimitConfig, "scheduleOverrideDeclineBudgetCapacity", 1500L);
        LoadingCache<String, Bucket> realBuckets = rateLimitConfig.scheduleOverrideDeclineBudgetBuckets();
        Bucket freshFullBucket = realBuckets.get(UUID.randomUUID().toString());

        boolean permitted = freshFullBucket.tryConsume(ScheduleOverrideConflictService.MAX_CONFLICTS_PER_WRITE);

        assertThat(permitted)
                .as("a single write declining exactly MAX_CONFLICTS_PER_WRITE (%d) bookings must always "
                        + "be satisfiable against a full aggregate budget bucket — capacity must exceed "
                        + "MAX_CONFLICTS_PER_WRITE, never charge proportionally against a bucket too "
                        + "small to ever hold one maximal legitimate request",
                        ScheduleOverrideConflictService.MAX_CONFLICTS_PER_WRITE)
                .isTrue();
    }

    // ── candidate-scan cap (backend-perf re-audit finding 3) ─────────────────────

    @Test
    void should_capScanAndFlagScanTruncated_when_rawCandidateCountExceedsScanCap() {
        // MAX_CANDIDATES_SCANNED is package-private specifically so this test can pin the exact
        // boundary without hand-copying the literal.
        List<OverrideConflictCandidate> overCap = java.util.stream.IntStream
                .range(0, ScheduleOverrideConflictService.MAX_CANDIDATES_SCANNED + 1)
                .mapToObj(i -> standaloneCandidate(UUID.randomUUID(),
                        LocalTime.of(0, 0).plusMinutes(i % 1440), LocalTime.of(0, 1).plusMinutes(i % 1440)))
                .toList();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(overCap);

        OverrideConflictPreviewResponse result = service.previewConflicts(
                ACTOR_ID, MASTER_ID, DATE, DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, null, null);

        assertThat(result.scanTruncated())
                .as("the raw candidate scan itself hit MAX_CANDIDATES_SCANNED before every row could be loaded")
                .isTrue();
        assertThat(result.totalCount())
                .as("totalCount is now only a LOWER BOUND — computed over the capped candidate set")
                .isEqualTo(ScheduleOverrideConflictService.MAX_CANDIDATES_SCANNED);
    }

    @Test
    void should_notFlagScanTruncated_when_rawCandidateCountIsUnderScanCap() {
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(standaloneCandidate(UUID.randomUUID(), LocalTime.of(10, 0), LocalTime.of(11, 0))));

        OverrideConflictPreviewResponse result = service.previewConflicts(
                ACTOR_ID, MASTER_ID, DATE, DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, null, null);

        assertThat(result.scanTruncated()).isFalse();
    }

    @Test
    void should_notFlagScanTruncated_when_rawCandidateCountEqualsScanCapExactly() {
        // Off-by-one boundary companion to should_capScanAndFlagScanTruncated_when_rawCandidateCount
        // ExceedsScanCap (which pins CAP + 1). Exactly MAX_CANDIDATES_SCANNED rows is the last value
        // that must NOT trip scanTruncated — the repository's Pageable.of(0, CAP + 1) "limit-plus-one"
        // trick only signals truncation when the extra sentinel row actually comes back.
        List<OverrideConflictCandidate> exactlyAtCap = java.util.stream.IntStream
                .range(0, ScheduleOverrideConflictService.MAX_CANDIDATES_SCANNED)
                .mapToObj(i -> standaloneCandidate(UUID.randomUUID(),
                        LocalTime.of(0, 0).plusMinutes(i % 1440), LocalTime.of(0, 1).plusMinutes(i % 1440)))
                .toList();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(exactlyAtCap);

        OverrideConflictPreviewResponse result = service.previewConflicts(
                ACTOR_ID, MASTER_ID, DATE, DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, null, null);

        assertThat(result.scanTruncated())
                .as("exactly MAX_CANDIDATES_SCANNED rows must NOT be flagged as scan-truncated")
                .isFalse();
        assertThat(result.totalCount())
                .as("every one of the exactly-at-cap candidates conflicts under DAY_OFF")
                .isEqualTo(ScheduleOverrideConflictService.MAX_CANDIDATES_SCANNED);
    }

    @Test
    void should_flagScanTruncatedButLeaveResultUntruncated_when_scanCapExceededButFewCandidatesActuallyConflict() {
        // Pins the independence of the two truncation signals (perf re-audit finding 3's whole
        // point): scanTruncated=true must NOT imply truncated=true. A raw scan that hits the
        // MAX_CANDIDATES_SCANNED cap only means the SCAN was capped — the vast majority of the
        // scanned rows may still fall inside the intended CUSTOM_HOURS/INTERVAL working hours and
        // never surface as a conflict at all, leaving the FILTERED conflict list well under the
        // separate MAX_PREVIEW_RESULTS (500) cap. Conflicting rows are placed FIRST in the returned
        // list so the scan-cap's prefix-truncation (see loadCandidates' subList) can only ever drop
        // "safe" rows, never one of the 11 real conflicts — keeping this test's arithmetic exact.
        List<OverrideConflictCandidate> conflicting = java.util.stream.IntStream.range(0, 11)
                .mapToObj(i -> standaloneCandidate(UUID.randomUUID(), LocalTime.of(20, 0), LocalTime.of(20, 1)))
                .toList();
        List<OverrideConflictCandidate> safe = java.util.stream.IntStream
                .range(0, ScheduleOverrideConflictService.MAX_CANDIDATES_SCANNED - 10)
                .mapToObj(i -> standaloneCandidate(UUID.randomUUID(),
                        LocalTime.of(9, 0).plusMinutes(i % 50), LocalTime.of(9, 0).plusMinutes((i % 50) + 1)))
                .toList();
        List<OverrideConflictCandidate> allRows =
                java.util.stream.Stream.concat(conflicting.stream(), safe.stream()).toList();
        // Total raw rows = MAX_CANDIDATES_SCANNED + 1 — one past the scan cap.
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(allRows);

        OverrideConflictPreviewResponse result = service.previewConflicts(
                ACTOR_ID, MASTER_ID, DATE, DATE, ScheduleExceptionKind.CUSTOM_HOURS, WeekdayMode.INTERVAL,
                List.of(new com.beautica.master.dto.WorkIntervalDto(LocalTime.of(9, 0), LocalTime.of(18, 0))),
                null);

        assertThat(result.scanTruncated())
                .as("the raw scan hit MAX_CANDIDATES_SCANNED before every row could be loaded")
                .isTrue();
        assertThat(result.truncated())
                .as("scanTruncated must NOT imply truncated — only the 11 candidates outside "
                        + "[09:00,18:00) actually conflict, far under the 500-row preview cap")
                .isFalse();
        assertThat(result.totalCount())
                .as("totalCount is a lower bound (scanTruncated=true) but still exactly the 11 real "
                        + "conflicts among the capped candidate set — none of them was the row the "
                        + "scan cap's prefix-truncation dropped")
                .isEqualTo(11);
        assertThat(result.conflicts()).hasSize(11);
    }

    // ── phase 580: override CLEAR (SCH-51) ─────────────────────────────────────

    private void givenTemplateDayUnderOverride(LocalTime from, LocalTime to) {
        when(masterScheduleService.resolveTemplateDaysUnderOverrides(MASTER_ID, DATE, DATE)).thenReturn(Map.of(
                DATE, new EffectiveDayResponse(DATE, EffectiveDaySource.TEMPLATE, List.of(new WorkIntervalDto(from, to)))));
    }

    private void givenBookingAt(UUID bookingId, LocalTime start, LocalTime end) {
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(standaloneCandidate(bookingId, start, end)));
    }

    @Test
    void should_declineBookingOutsideTemplate_when_clearWithCancelOverlapping() {
        UUID bookingId = UUID.randomUUID();
        when(dateMath.isEditable(DATE)).thenReturn(true);
        when(masterScheduleService.hasOverride(MASTER_ID, DATE)).thenReturn(true);
        givenTemplateDayUnderOverride(LocalTime.of(14, 30), LocalTime.of(21, 0));
        givenBookingAt(bookingId, LocalTime.of(10, 0), LocalTime.of(11, 0));
        when(extraHoursService.findExtrasInRange(MASTER_ID, DATE, DATE)).thenReturn(Map.of());

        service.applyOverrideClearWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, true);

        verify(masterScheduleService).clearOverride(ACTOR_ID, MASTER_ID, DATE);
        ArgumentCaptor<StatusUpdateRequest> captor = ArgumentCaptor.forClass(StatusUpdateRequest.class);
        verify(bookingService).declineBookingForBatch(eq(ACTOR_ID), eq(bookingId), captor.capture());
        assertThat(captor.getValue().cancellationReason()).isEqualTo(CancellationReason.PROVIDER_UNAVAILABLE);
        verify(inAppNotificationService).notifyBookingEventsBulk(
                eq(InAppNotificationType.BOOKING_DECLINED), any(), eq(ACTOR_ID));
    }

    @Test
    void should_throw409AndWriteNothing_when_clearStrandsBookingWithoutConsent() {
        when(dateMath.isEditable(DATE)).thenReturn(true);
        when(masterScheduleService.hasOverride(MASTER_ID, DATE)).thenReturn(true);
        givenTemplateDayUnderOverride(LocalTime.of(14, 30), LocalTime.of(21, 0));
        givenBookingAt(UUID.randomUUID(), LocalTime.of(10, 0), LocalTime.of(11, 0));
        when(extraHoursService.findExtrasInRange(MASTER_ID, DATE, DATE)).thenReturn(Map.of());

        assertThatThrownBy(() -> service.applyOverrideClearWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, false))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT));

        verify(masterScheduleService, never()).clearOverride(any(), any(), any());
        verifyNoInteractions(appointmentTransitionService);
        verify(bookingService, never()).declineBookingForBatch(any(), any(), any());
    }

    @Test
    void should_clearWithoutDeclining_when_bookingInsideTemplateDay() {
        when(dateMath.isEditable(DATE)).thenReturn(true);
        when(masterScheduleService.hasOverride(MASTER_ID, DATE)).thenReturn(true);
        givenTemplateDayUnderOverride(LocalTime.of(9, 0), LocalTime.of(20, 0));
        givenBookingAt(UUID.randomUUID(), LocalTime.of(10, 0), LocalTime.of(11, 0));
        when(extraHoursService.findExtrasInRange(MASTER_ID, DATE, DATE)).thenReturn(Map.of());

        service.applyOverrideClearWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, false);

        verify(masterScheduleService).clearOverride(ACTOR_ID, MASTER_ID, DATE);
        verify(bookingService, never()).declineBookingForBatch(any(), any(), any());
    }

    @Test
    void should_keepBookingInsideExtras_when_clearJudgesTemplateUnionExtras() {
        when(dateMath.isEditable(DATE)).thenReturn(true);
        when(masterScheduleService.hasOverride(MASTER_ID, DATE)).thenReturn(true);
        givenTemplateDayUnderOverride(LocalTime.of(14, 30), LocalTime.of(21, 0));
        givenBookingAt(UUID.randomUUID(), LocalTime.of(10, 0), LocalTime.of(11, 0));
        when(extraHoursService.findExtrasInRange(MASTER_ID, DATE, DATE)).thenReturn(Map.of(DATE, new ExtraHoursDto(
                WeekdayMode.INTERVAL, List.of(new WorkIntervalDto(LocalTime.of(9, 0), LocalTime.of(12, 0))), List.of())));

        service.applyOverrideClearWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, false);

        verify(masterScheduleService).clearOverride(ACTOR_ID, MASTER_ID, DATE);
        verify(bookingService, never()).declineBookingForBatch(any(), any(), any());
    }

    @Test
    void should_beCheapNoOp_when_dateHasNoOverride() {
        when(dateMath.isEditable(DATE)).thenReturn(true);
        when(masterScheduleService.hasOverride(MASTER_ID, DATE)).thenReturn(false);

        service.applyOverrideClearWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, false);

        verify(masterScheduleService).requireScheduleManagementAuthority(ACTOR_ID, MASTER_ID);
        verify(bookingRepository, never()).acquireAdvisoryLockWithTimeout(any());
        verify(bookingRepository, never()).findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any());
        verify(masterScheduleService, never()).clearOverride(any(), any(), any());
    }

    @Test
    void should_throwForbiddenBeforeNoOp_when_actorForeignAndDateHasNoOverride() {
        when(dateMath.isEditable(DATE)).thenReturn(true);
        when(masterScheduleService.requireScheduleManagementAuthority(ACTOR_ID, MASTER_ID))
                .thenThrow(new ForbiddenException("no"));

        assertThatThrownBy(() -> service.applyOverrideClearWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, false))
                .isInstanceOf(ForbiddenException.class);

        verify(masterScheduleService, never()).hasOverride(any(), any());
    }

    @Test
    void should_skipTemplateLookup_when_clearScanIsEmpty() {
        when(dateMath.isEditable(DATE)).thenReturn(true);
        when(masterScheduleService.hasOverride(MASTER_ID, DATE)).thenReturn(true);
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of());

        service.applyOverrideClearWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, false);

        verify(masterScheduleService, never()).resolveTemplateDaysUnderOverrides(any(), any(), any());
        verify(masterScheduleService).clearOverride(ACTOR_ID, MASTER_ID, DATE);
    }

    @Test
    void should_skipTemplateLookup_when_previewClearScanIsEmpty() {
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of());

        OverrideConflictPreviewResponse result = service.previewClearConflicts(ACTOR_ID, MASTER_ID, DATE, DATE);

        assertThat(result.conflicts()).isEmpty();
        verify(masterScheduleService, never()).resolveTemplateDaysUnderOverrides(any(), any(), any());
    }

    @Test
    void should_throw409EvenWithConsent_when_clearStrandsMoreThanCap() {
        when(dateMath.isEditable(DATE)).thenReturn(true);
        when(masterScheduleService.hasOverride(MASTER_ID, DATE)).thenReturn(true);
        givenTemplateDayUnderOverride(LocalTime.of(22, 0), LocalTime.of(23, 0));
        List<OverrideConflictCandidate> many = java.util.stream.IntStream
                .range(0, ScheduleOverrideConflictService.MAX_CONFLICTS_PER_WRITE + 1)
                .mapToObj(i -> standaloneCandidate(UUID.randomUUID(),
                        LocalTime.of(9, 0).plusMinutes(i), LocalTime.of(9, 1).plusMinutes(i)))
                .toList();
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(many);
        when(extraHoursService.findExtrasInRange(MASTER_ID, DATE, DATE)).thenReturn(Map.of());

        assertThatThrownBy(() -> service.applyOverrideClearWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, true))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT));

        verify(masterScheduleService, never()).clearOverride(any(), any(), any());
    }

    @Test
    void should_throw400WithoutLock_when_clearTargetsPastDate() {
        when(dateMath.isEditable(DATE)).thenReturn(false);

        assertThatThrownBy(() -> service.applyOverrideClearWithConflictHandling(ACTOR_ID, MASTER_ID, DATE, true))
                .isInstanceOf(BusinessException.class);

        verify(bookingRepository, never()).acquireAdvisoryLockWithTimeout(any());
    }

    @Test
    void should_reportOnlyStrandedBookingsAndWriteNothing_when_previewClear() {
        UUID stranded = UUID.randomUUID();
        givenTemplateDayUnderOverride(LocalTime.of(14, 30), LocalTime.of(21, 0));
        when(extraHoursService.findExtrasInRange(MASTER_ID, DATE, DATE)).thenReturn(Map.of());
        when(bookingRepository.findConfirmedCandidatesForOverrideConflictCheck(any(), any(), any(), any()))
                .thenReturn(List.of(
                        standaloneCandidate(stranded, LocalTime.of(10, 0), LocalTime.of(11, 0)),
                        standaloneCandidate(UUID.randomUUID(), LocalTime.of(15, 0), LocalTime.of(16, 0))));

        OverrideConflictPreviewResponse result = service.previewClearConflicts(ACTOR_ID, MASTER_ID, DATE, DATE);

        assertThat(result.conflicts()).extracting(OverrideConflictResponse::bookingId).containsExactly(stranded);
        verify(masterScheduleService).requireScheduleManagementAuthority(ACTOR_ID, MASTER_ID);
        verify(masterScheduleService, never()).clearOverride(any(), any(), any());
        verifyNoInteractions(appointmentTransitionService, inAppNotificationService);
    }
}
