package com.beautica.master.timeblock;

import com.beautica.booking.service.MasterTimeBlockBookingGate;
import com.beautica.booking.service.SlotCalculationService;
import com.beautica.common.TimeZones;
import com.beautica.common.exception.FieldValidationException;
import com.beautica.common.exception.ForbiddenException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.exception.TimeBlockBookingConflictException;
import com.beautica.common.exception.TimeBlockLimitReachedException;
import com.beautica.common.security.AuthorizationService;
import com.beautica.config.BookingSmsProperties;
import com.beautica.master.entity.Master;
import com.beautica.master.repository.MasterRepository;
import com.beautica.master.timeblock.dto.TimeBlockRequest;
import com.beautica.master.timeblock.dto.TimeBlockResponse;
import com.beautica.master.timeblock.entity.MasterTimeBlock;
import com.beautica.master.timeblock.repository.MasterTimeBlockRepository;
import com.beautica.master.timeblock.service.MasterTimeBlockService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MasterTimeBlockServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-07T08:00:00Z");
    private static final UUID ACTOR = UUID.randomUUID();
    private static final UUID MASTER_ID = UUID.randomUUID();

    @Mock
    private MasterTimeBlockRepository repository;
    @Mock
    private MasterRepository masterRepository;
    @Mock
    private AuthorizationService authz;
    @Mock
    private MasterTimeBlockBookingGate bookingGate;
    @Mock
    private SlotCalculationService slotCalculationService;
    @Mock
    private Master master;

    private MasterTimeBlockService service;

    @BeforeEach
    void setUp() {
        service = new MasterTimeBlockService(repository, masterRepository, authz, bookingGate,
                slotCalculationService, new BookingSmsProperties(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private void masterExists() {
        when(masterRepository.findByIdWithUserAndSalon(MASTER_ID)).thenReturn(Optional.of(master));
    }

    private static OffsetDateTime at(String iso) {
        return OffsetDateTime.parse(iso);
    }

    private static TimeBlockRequest request(String from, String to, String description) {
        return new TimeBlockRequest(at(from), at(to), description);
    }

    private TimeBlockRequest valid() {
        return request("2026-12-08T10:00:00Z", "2026-12-08T11:00:00Z", "Стоматолог");
    }

    private FieldValidationException createRejected(TimeBlockRequest request) {
        masterExists();
        return (FieldValidationException) catchCreate(request);
    }

    private Throwable catchCreate(TimeBlockRequest request) {
        return org.assertj.core.api.Assertions.catchThrowable(() -> service.create(ACTOR, MASTER_ID, request));
    }

    @Test
    void should_persistTrimmedNote_when_requestValid() {
        masterExists();
        when(repository.save(any(MasterTimeBlock.class))).thenAnswer(i -> i.getArgument(0));

        TimeBlockResponse response = service.create(ACTOR, MASTER_ID,
                request("2026-12-08T10:00:00Z", "2026-12-08T11:00:00Z", "  Стоматолог  "));

        assertThat(response.description()).isEqualTo("Стоматолог");
        assertThat(response.startsAt()).isEqualTo(at("2026-12-08T10:00:00Z"));
    }

    @Test
    void should_takeLockBeforeConflictCheckAndSave_when_creating() {
        masterExists();
        when(repository.save(any(MasterTimeBlock.class))).thenAnswer(i -> i.getArgument(0));

        service.create(ACTOR, MASTER_ID, valid());

        InOrder order = inOrder(authz, bookingGate, repository);
        order.verify(authz).enforceCanManageMasterTimeBlocks(ACTOR, master);
        order.verify(bookingGate).lockMaster(MASTER_ID);
        order.verify(bookingGate).assertNoHeldBooking(eq(MASTER_ID), any(Instant.class), any(Instant.class));
        order.verify(repository).save(any(MasterTimeBlock.class));
    }

    @Test
    void should_evictSlotCaches_when_noteCreated() {
        masterExists();
        when(repository.save(any(MasterTimeBlock.class))).thenAnswer(i -> i.getArgument(0));

        service.create(ACTOR, MASTER_ID, valid());

        verify(slotCalculationService).evictMasterAvailabilityCaches(MASTER_ID);
    }

    @Test
    void should_rejectWithEndError_when_endNotAfterStart() {
        FieldValidationException ex = createRejected(
                request("2026-12-08T10:00:00Z", "2026-12-08T10:00:00Z", "x"));

        assertThat(ex.getErrors()).containsKey("endsAt");
        verify(repository, never()).save(any());
    }

    @Test
    void should_rejectWithEndError_when_endInThePast() {
        FieldValidationException ex = createRejected(
                request("2026-12-06T10:00:00Z", "2026-12-06T11:00:00Z", "x"));

        assertThat(ex.getErrors()).containsEntry("endsAt", "Must be in the future");
    }

    @Test
    void should_rejectWithEndError_when_endBeyondHorizon() {
        // Kyiv "today" is 2026-12-07; horizon end = start of (today + 731 days) in Kyiv.
        LocalDate lastDay = LocalDate.of(2026, 12, 7).plusDays(730);
        Instant horizonEnd = lastDay.plusDays(1).atStartOfDay(TimeZones.KYIV).toInstant();
        OffsetDateTime beyond = OffsetDateTime.ofInstant(horizonEnd.plusSeconds(60), ZoneOffset.UTC);

        FieldValidationException ex = createRejected(new TimeBlockRequest(at("2026-12-08T10:00:00Z"), beyond, "x"));

        assertThat(ex.getErrors()).containsEntry("endsAt", "Is beyond the booking horizon");
    }

    @Test
    void should_accept_when_endExactlyAtHorizonEnd() {
        masterExists();
        when(repository.save(any(MasterTimeBlock.class))).thenAnswer(i -> i.getArgument(0));
        Instant horizonEnd = LocalDate.of(2026, 12, 7).plusDays(731).atStartOfDay(TimeZones.KYIV).toInstant();

        TimeBlockResponse response = service.create(ACTOR, MASTER_ID, new TimeBlockRequest(
                at("2026-12-08T10:00:00Z"), OffsetDateTime.ofInstant(horizonEnd, ZoneOffset.UTC), "Відпустка"));

        assertThat(response.endsAt().toInstant()).isEqualTo(horizonEnd);
    }

    @Test
    void should_rejectSecondsError_when_startHasSeconds() {
        FieldValidationException ex = createRejected(
                request("2026-12-08T10:00:30Z", "2026-12-08T11:00:00Z", "x"));

        assertThat(ex.getErrors()).containsEntry("startsAt", "Seconds must be zero");
    }

    @Test
    void should_rejectDescription_when_blank() {
        FieldValidationException ex = createRejected(
                request("2026-12-08T10:00:00Z", "2026-12-08T11:00:00Z", "   "));

        assertThat(ex.getErrors()).containsKey("description");
    }

    @Test
    void should_rejectDescription_when_201Characters() {
        FieldValidationException ex = createRejected(
                request("2026-12-08T10:00:00Z", "2026-12-08T11:00:00Z", "a".repeat(201)));

        assertThat(ex.getErrors()).containsKey("description");
    }

    @Test
    void should_acceptDescription_when_200CharactersAfterTrim() {
        masterExists();
        when(repository.save(any(MasterTimeBlock.class))).thenAnswer(i -> i.getArgument(0));

        TimeBlockResponse response = service.create(ACTOR, MASTER_ID,
                request("2026-12-08T10:00:00Z", "2026-12-08T11:00:00Z", " " + "a".repeat(200) + " "));

        assertThat(response.description()).hasSize(200);
    }

    @Test
    void should_notSave_when_bookingConflict() {
        masterExists();
        doThrow(new TimeBlockBookingConflictException(List.of(new TimeBlockBookingConflictException.Conflict(
                UUID.randomUUID(), at("2026-12-08T10:00:00Z"), at("2026-12-08T11:00:00Z"), "Манікюр", "Оксана"))))
                .when(bookingGate).assertNoHeldBooking(eq(MASTER_ID), any(Instant.class), any(Instant.class));

        assertThatThrownBy(() -> service.create(ACTOR, MASTER_ID, valid()))
                .isInstanceOf(TimeBlockBookingConflictException.class)
                .satisfies(e -> assertThat(((TimeBlockBookingConflictException) e).getConflicts()).hasSize(1));

        verify(repository, never()).save(any());
        verify(slotCalculationService, never()).evictMasterAvailabilityCaches(any());
    }

    @Test
    void should_throwForbidden_when_actorCannotManageMaster() {
        masterExists();
        doThrow(new ForbiddenException("Access denied")).when(authz).enforceCanManageMasterTimeBlocks(ACTOR, master);

        assertThatThrownBy(() -> service.create(ACTOR, MASTER_ID, valid())).isInstanceOf(ForbiddenException.class);

        verifyNoInteractions(bookingGate);
    }

    @Test
    void should_throwNotFound_when_masterUnknown() {
        when(masterRepository.findByIdWithUserAndSalon(MASTER_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.create(ACTOR, MASTER_ID, valid())).isInstanceOf(NotFoundException.class);
    }

    @Test
    void should_updateAndEvict_when_editingOwnNote() {
        masterExists();
        UUID blockId = UUID.randomUUID();
        MasterTimeBlock block = MasterTimeBlock.create(MASTER_ID, NOW.plusSeconds(86_400), NOW.plusSeconds(90_000), "old", ACTOR);
        when(repository.findByIdAndMasterId(blockId, MASTER_ID)).thenReturn(Optional.of(block));
        when(repository.saveAndFlush(block)).thenReturn(block);

        TimeBlockResponse response = service.update(ACTOR, MASTER_ID, blockId, valid());

        assertThat(response.description()).isEqualTo("Стоматолог");
        verify(bookingGate).lockMaster(MASTER_ID);
        verify(slotCalculationService).evictMasterAvailabilityCaches(MASTER_ID);
    }

    @Test
    void should_throwLimitReached_when_expiredNoteEditedBackIntoFutureAtCap() {
        masterExists();
        UUID blockId = UUID.randomUUID();
        MasterTimeBlock block = MasterTimeBlock.create(MASTER_ID, NOW.minusSeconds(7_200), NOW.minusSeconds(3_600), "old", ACTOR);
        when(repository.findByIdAndMasterId(blockId, MASTER_ID)).thenReturn(Optional.of(block));
        when(repository.countByMasterIdAndEndsAtAfter(MASTER_ID, NOW)).thenReturn(500L);

        assertThatThrownBy(() -> service.update(ACTOR, MASTER_ID, blockId, valid()))
                .isInstanceOf(TimeBlockLimitReachedException.class);

        verify(repository, never()).saveAndFlush(any());
        verify(bookingGate, never()).assertNoHeldBooking(any(), any(), any());
    }

    @Test
    void should_updateWithoutCountingCap_when_futureNoteEditedAtCap() {
        masterExists();
        UUID blockId = UUID.randomUUID();
        MasterTimeBlock block = MasterTimeBlock.create(MASTER_ID, NOW.plusSeconds(86_400), NOW.plusSeconds(90_000), "old", ACTOR);
        when(repository.findByIdAndMasterId(blockId, MASTER_ID)).thenReturn(Optional.of(block));
        when(repository.saveAndFlush(block)).thenReturn(block);

        service.update(ACTOR, MASTER_ID, blockId, valid());

        verify(repository, never()).countByMasterIdAndEndsAtAfter(any(), any());
        verify(repository).saveAndFlush(block);
    }

    @Test
    void should_throwNotFound_when_updatingForeignBlock() {
        masterExists();
        UUID blockId = UUID.randomUUID();
        when(repository.findByIdAndMasterId(blockId, MASTER_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.update(ACTOR, MASTER_ID, blockId, valid()))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void should_deleteAndEvict_when_deletingOwnNote() {
        masterExists();
        UUID blockId = UUID.randomUUID();
        MasterTimeBlock block = MasterTimeBlock.create(MASTER_ID, NOW.plusSeconds(86_400), NOW.plusSeconds(90_000), "old", ACTOR);
        when(repository.findByIdAndMasterId(blockId, MASTER_ID)).thenReturn(Optional.of(block));

        service.delete(ACTOR, MASTER_ID, blockId);

        verify(bookingGate).lockMaster(MASTER_ID);
        verify(repository).delete(block);
        verify(slotCalculationService).evictMasterAvailabilityCaches(MASTER_ID);
    }

    @Test
    void should_rejectWindow_when_longerThan93Days() {
        masterExists();
        OffsetDateTime from = at("2026-12-08T00:00:00Z");

        assertThatThrownBy(() -> service.list(ACTOR, MASTER_ID, from, from.plusDays(94)))
                .isInstanceOf(FieldValidationException.class);
    }

    @Test
    void should_rejectWindow_when_toNotAfterFrom() {
        masterExists();
        OffsetDateTime from = at("2026-12-08T00:00:00Z");

        assertThatThrownBy(() -> service.list(ACTOR, MASTER_ID, from, from))
                .isInstanceOf(FieldValidationException.class);
    }

    @Test
    void should_listOverlappingNotes_when_windowWithin93Days() {
        masterExists();
        OffsetDateTime from = at("2026-12-08T00:00:00Z");
        MasterTimeBlock block = MasterTimeBlock.create(MASTER_ID, from.toInstant().plusSeconds(3600),
                from.toInstant().plusSeconds(7200), "Стоматолог", ACTOR);
        when(repository.findOverlapping(MASTER_ID, from.toInstant(), from.plusDays(93).toInstant()))
                .thenReturn(List.of(block));

        List<TimeBlockResponse> result = service.list(ACTOR, MASTER_ID, from, from.plusDays(93));

        assertThat(result).extracting(TimeBlockResponse::description).containsExactly("Стоматолог");
    }

    @Test
    void should_throwForbidden_when_actorCannotReadSchedule() {
        masterExists();
        doThrow(new ForbiddenException("Access denied")).when(authz).enforceCanReadMasterSchedule(ACTOR, master);
        OffsetDateTime from = at("2026-12-08T00:00:00Z");

        assertThatThrownBy(() -> service.list(ACTOR, MASTER_ID, from, from.plusDays(7)))
                .isInstanceOf(ForbiddenException.class);

        verify(repository, never()).findOverlapping(any(), any(), any());
    }

    @Test
    void should_throwLimitReached_when_501stFutureNote() {
        masterExists();
        when(repository.countByMasterIdAndEndsAtAfter(MASTER_ID, NOW)).thenReturn(500L);

        assertThatThrownBy(() -> service.create(ACTOR, MASTER_ID, valid()))
                .isInstanceOf(TimeBlockLimitReachedException.class);

        verify(repository, never()).save(any());
        verify(bookingGate, never()).assertNoHeldBooking(any(), any(), any());
    }

    @Test
    void should_countFutureNotesAfterLock_when_creating() {
        masterExists();
        when(repository.countByMasterIdAndEndsAtAfter(MASTER_ID, NOW)).thenReturn(499L);
        when(repository.save(any(MasterTimeBlock.class))).thenAnswer(i -> i.getArgument(0));

        service.create(ACTOR, MASTER_ID, valid());

        InOrder order = inOrder(bookingGate, repository);
        order.verify(bookingGate).lockMaster(MASTER_ID);
        order.verify(repository).countByMasterIdAndEndsAtAfter(MASTER_ID, NOW);
    }

    @Test
    void should_rejectStartError_when_startTooFarInPast() {
        FieldValidationException ex = createRejected(
                request("1970-01-01T00:00:00Z", "2026-12-08T11:00:00Z", "Стоматолог"));

        assertThat(ex.getErrors()).containsKey("startsAt");
    }

    @Test
    void should_notTakeLock_when_requestInvalid() {
        createRejected(request("2026-12-08T10:00:00Z", "2026-12-08T10:00:00Z", "Стоматолог"));

        verify(bookingGate, never()).lockMaster(any());
    }
}
