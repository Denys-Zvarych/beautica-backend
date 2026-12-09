package com.beautica.clientnote.service;

import com.beautica.booking.enums.BookingStatus;
import com.beautica.clientnote.repository.NoteBookingContext;
import com.beautica.common.exception.NotFoundException;
import com.beautica.master.entity.MasterType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ClientNoteAccessPolicy — ownership gate and create window (phase 622, D4/D10)")
class ClientNoteAccessPolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");

    private final ClientNoteAccessPolicy policy = new ClientNoteAccessPolicy();

    private static NoteBookingContext booking(UUID masterUserId, MasterType type, UUID salonId, BookingStatus status,
                                              Instant startsAt) {
        return new NoteBookingContext(UUID.randomUUID(), UUID.randomUUID(), masterUserId, type, salonId, status,
                OffsetDateTime.ofInstant(startsAt, ZoneOffset.UTC), null, null, null, null, "Манікюр", "nails");
    }

    @Test
    @DisplayName("the independent master who owns the master row is the owner")
    void should_beOwner_when_independentMasterOwnsTheBooking() {
        UUID actor = UUID.randomUUID();
        NoteBookingContext booking = booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.COMPLETED, NOW);

        assertThat(policy.isOwner(actor, booking)).isTrue();
    }

    @Test
    @DisplayName("another user, a null actor, a salon booking or a salon master row is not the owner")
    void should_notBeOwner_when_otherUserNullActorOrSalonBooking() {
        UUID actor = UUID.randomUUID();
        NoteBookingContext own = booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.COMPLETED, NOW);
        NoteBookingContext salonBooking = booking(actor, MasterType.INDEPENDENT_MASTER, UUID.randomUUID(),
                BookingStatus.COMPLETED, NOW);
        NoteBookingContext salonMaster = booking(actor, MasterType.SALON_MASTER, null, BookingStatus.COMPLETED, NOW);

        assertThat(policy.isOwner(UUID.randomUUID(), own)).isFalse();
        assertThat(policy.isOwner(null, own)).isFalse();
        assertThat(policy.isOwner(actor, salonBooking)).isFalse();
        assertThat(policy.isOwner(actor, salonMaster)).isFalse();
    }

    @Test
    @DisplayName("requireOwner throws NotFound (no existence leak) when the caller is not the owner")
    void should_throwNotFound_when_callerIsNotOwner() {
        NoteBookingContext booking = booking(UUID.randomUUID(), MasterType.INDEPENDENT_MASTER, null,
                BookingStatus.COMPLETED, NOW);
        UUID stranger = UUID.randomUUID();

        assertThatThrownBy(() -> policy.requireOwner(stranger, booking)).isInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("requireOwner passes for the owner")
    void should_notThrow_when_callerIsOwner() {
        UUID actor = UUID.randomUUID();
        NoteBookingContext booking = booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.COMPLETED, NOW);

        policy.requireOwner(actor, booking);
    }

    @Test
    @DisplayName("canCreate: COMPLETED always; CONFIRMED only once started (startsAt <= now, boundary inclusive)")
    void should_allowCreate_when_completedOrConfirmedAndStarted() {
        UUID actor = UUID.randomUUID();

        assertThat(policy.canCreate(booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.COMPLETED,
                NOW.plusSeconds(86_400)), NOW)).isTrue();
        assertThat(policy.canCreate(booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.CONFIRMED,
                NOW.minusSeconds(1)), NOW)).isTrue();
        assertThat(policy.canCreate(booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.CONFIRMED, NOW),
                NOW)).isTrue();
    }

    @Test
    @DisplayName("canCreate (CLI-106): a detached client or anonymised guest PII is never writable, even COMPLETED; no phone is fine")
    void should_refuseCreate_when_clientDetachedOrGuestAnonymised() {
        UUID master = UUID.randomUUID();
        NoteBookingContext base = booking(master, MasterType.INDEPENDENT_MASTER, null, BookingStatus.COMPLETED, NOW);
        NoteBookingContext detached = withFlags(base, null, NOW);
        NoteBookingContext anonymised = withFlags(base, NOW, null);

        assertThat(policy.canCreate(detached, NOW)).isFalse();
        assertThat(policy.canCreate(anonymised, NOW)).isFalse();
        assertThat(policy.canCreate(base, NOW)).as("no phone, nothing erased").isTrue();
    }

    private static NoteBookingContext withFlags(NoteBookingContext b, Instant anonymisedAt, Instant detachedAt) {
        return new NoteBookingContext(b.bookingId(), b.masterId(), b.masterUserId(), b.masterType(), b.salonId(),
                b.status(), b.startsAt(), b.clientId(), b.guestPhone(), anonymisedAt, detachedAt, b.serviceName(),
                b.categoryRaw());
    }

    @Test
    @DisplayName("canCreate: a CONFIRMED booking in the future and any other status are not writable")
    void should_refuseCreate_when_confirmedInFutureOrOtherStatus() {
        UUID actor = UUID.randomUUID();

        assertThat(policy.canCreate(booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.CONFIRMED,
                NOW.plusSeconds(1)), NOW)).isFalse();
        assertThat(policy.canCreate(booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.CANCELLED,
                NOW.minusSeconds(3600)), NOW)).isFalse();
    }
}
