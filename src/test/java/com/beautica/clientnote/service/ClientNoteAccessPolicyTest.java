package com.beautica.clientnote.service;

import com.beautica.auth.Role;
import com.beautica.booking.enums.BookingStatus;
import com.beautica.clientnote.repository.NoteBookingContext;
import com.beautica.common.exception.ForbiddenException;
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

@DisplayName("ClientNoteAccessPolicy — writer gate, read matrix and create window (phase 622 D4/D10, 624 D1/D2/D7)")
class ClientNoteAccessPolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");

    private final ClientNoteAccessPolicy policy = new ClientNoteAccessPolicy();

    private static NoteBookingContext booking(UUID masterUserId, MasterType type, UUID salonId, BookingStatus status,
                                              Instant startsAt) {
        return new NoteBookingContext(UUID.randomUUID(), UUID.randomUUID(), masterUserId, type, salonId, status,
                OffsetDateTime.ofInstant(startsAt, ZoneOffset.UTC), null, null, null, null, "Манікюр", "nails");
    }

    private static NoteBookingContext salonBooking(UUID masterUserId, MasterType type, boolean masterActive) {
        UUID salon = UUID.randomUUID();
        return new NoteBookingContext(UUID.randomUUID(), UUID.randomUUID(), masterUserId, type, salon,
                BookingStatus.COMPLETED, OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC), null, null, null, null,
                "Манікюр", "nails", masterActive, salon, null, null);
    }

    @Test
    @DisplayName("the independent master who owns the master row is the performing master")
    void should_bePerformingMaster_when_independentMasterOwnsTheBooking() {
        UUID actor = UUID.randomUUID();
        NoteBookingContext booking = booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.COMPLETED, NOW);

        assertThat(policy.isPerformingMaster(actor, booking)).isTrue();
    }

    @Test
    @DisplayName("another user, a null actor, an independent row with a salon or a salon-typed row without one is not the performing master")
    void should_notBePerformingMaster_when_otherUserNullActorOrInconsistentRow() {
        UUID actor = UUID.randomUUID();
        NoteBookingContext own = booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.COMPLETED, NOW);
        NoteBookingContext independentWithSalon = booking(actor, MasterType.INDEPENDENT_MASTER, UUID.randomUUID(),
                BookingStatus.COMPLETED, NOW);
        NoteBookingContext salonMasterNoSalon = booking(actor, MasterType.SALON_MASTER, null, BookingStatus.COMPLETED, NOW);

        assertThat(policy.isPerformingMaster(UUID.randomUUID(), own)).isFalse();
        assertThat(policy.isPerformingMaster(null, own)).isFalse();
        assertThat(policy.isPerformingMaster(actor, independentWithSalon)).isFalse();
        assertThat(policy.isPerformingMaster(actor, salonMasterNoSalon)).isFalse();
    }

    @Test
    @DisplayName("D1: a salon master and the owner-as-master row perform their own bookings while the row is active; a deactivated row or a detached one (no user) does not")
    void should_bePerformingMaster_when_salonMasterOrOwnerRowActive() {
        UUID actor = UUID.randomUUID();

        assertThat(policy.isPerformingMaster(actor, salonBooking(actor, MasterType.SALON_MASTER, true))).isTrue();
        assertThat(policy.isPerformingMaster(actor, salonBooking(actor, MasterType.SALON_OWNER, true))).isTrue();
        assertThat(policy.isPerformingMaster(actor, salonBooking(actor, MasterType.SALON_MASTER, false))).isFalse();
        assertThat(policy.isPerformingMaster(actor, salonBooking(null, MasterType.SALON_MASTER, true))).isFalse();
        assertThat(policy.isPerformingMaster(UUID.randomUUID(), salonBooking(actor, MasterType.SALON_MASTER, true)))
                .isFalse();
    }

    @Test
    @DisplayName("requireWriter: NotFound (no existence leak) for a master / admin / client who did not perform the booking")
    void should_throwNotFound_when_callerIsNotThePerformingMaster() {
        NoteBookingContext booking = booking(UUID.randomUUID(), MasterType.INDEPENDENT_MASTER, null,
                BookingStatus.COMPLETED, NOW);
        UUID stranger = UUID.randomUUID();

        assertThatThrownBy(() -> policy.requireWriter(stranger, Role.INDEPENDENT_MASTER, booking))
                .isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> policy.requireWriter(stranger, Role.SALON_MASTER, booking))
                .isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> policy.requireWriter(stranger, Role.SALON_ADMIN, booking))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("D7: requireWriter is Forbidden for a SALON_OWNER who did not perform the booking, passes for the performing owner")
    void should_throwForbidden_when_ownerWritesAMastersBooking() {
        UUID owner = UUID.randomUUID();
        NoteBookingContext mastersBooking = salonBooking(UUID.randomUUID(), MasterType.SALON_MASTER, true);
        NoteBookingContext ownBooking = salonBooking(owner, MasterType.SALON_OWNER, true);

        assertThatThrownBy(() -> policy.requireWriter(owner, Role.SALON_OWNER, mastersBooking))
                .isInstanceOf(ForbiddenException.class);
        policy.requireWriter(owner, Role.SALON_OWNER, ownBooking);
    }

    @Test
    @DisplayName("requirePerformingMaster passes for the performer and is NotFound otherwise")
    void should_requirePerformingMaster() {
        UUID actor = UUID.randomUUID();
        NoteBookingContext booking = booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.COMPLETED, NOW);

        policy.requirePerformingMaster(actor, booking);
        assertThatThrownBy(() -> policy.requirePerformingMaster(UUID.randomUUID(), booking))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("D2 canRead: the author always; the owner every salon note; the admin all but the owner's row (even with the author gone); a master only own")
    void should_applyReadMatrix() {
        UUID viewer = UUID.randomUUID();
        UUID someoneElse = UUID.randomUUID();
        NoteBookingContext mastersBooking = salonBooking(someoneElse, MasterType.SALON_MASTER, true);
        NoteBookingContext ownersBooking = salonBooking(someoneElse, MasterType.SALON_OWNER, true);
        NoteBookingContext departed = salonBooking(null, MasterType.SALON_MASTER, false);
        NoteBookingContext independent = booking(someoneElse, MasterType.INDEPENDENT_MASTER, null,
                BookingStatus.COMPLETED, NOW);

        assertThat(policy.canRead(viewer, Role.SALON_MASTER, viewer, mastersBooking)).as("author").isTrue();
        assertThat(policy.canRead(viewer, Role.SALON_MASTER, someoneElse, mastersBooking)).as("S2").isFalse();
        assertThat(policy.canRead(viewer, Role.SALON_OWNER, someoneElse, mastersBooking)).as("S4").isTrue();
        assertThat(policy.canRead(viewer, Role.SALON_OWNER, null, departed)).as("S8 departed").isTrue();
        assertThat(policy.canRead(viewer, Role.SALON_ADMIN, someoneElse, mastersBooking)).as("S5").isTrue();
        assertThat(policy.canRead(viewer, Role.SALON_ADMIN, someoneElse, ownersBooking)).as("S6").isFalse();
        assertThat(policy.canRead(viewer, Role.SALON_ADMIN, null, departed)).as("departed master's note").isTrue();
        assertThat(policy.canRead(viewer, Role.SALON_OWNER, someoneElse, independent)).as("no salon").isFalse();
        assertThat(policy.canRead(viewer, Role.CLIENT, someoneElse, mastersBooking)).as("S11").isFalse();
    }

    @Test
    @DisplayName("D2/D7 isEditable: only the author, never the admin")
    void should_beEditable_onlyForTheAuthor() {
        UUID viewer = UUID.randomUUID();
        NoteBookingContext own = salonBooking(viewer, MasterType.SALON_MASTER, true);

        assertThat(policy.isEditable(viewer, Role.SALON_OWNER, viewer, own)).isTrue();
        assertThat(policy.isEditable(viewer, Role.SALON_MASTER, viewer, own)).isTrue();
        assertThat(policy.isEditable(viewer, Role.SALON_OWNER, UUID.randomUUID(), own)).isFalse();
        assertThat(policy.isEditable(viewer, Role.SALON_OWNER, null, own)).isFalse();
        assertThat(policy.isEditable(viewer, Role.SALON_ADMIN, viewer, own)).isFalse();
    }

    @Test
    @DisplayName("CLI-E20 isEditable: a rotated / inactive salon author reads own old note read-only; an independent master is unchanged")
    void should_notBeEditable_when_authorNoLongerWritesTheSalonBooking() {
        UUID viewer = UUID.randomUUID();
        UUID salon = UUID.randomUUID();
        NoteBookingContext rotated = new NoteBookingContext(UUID.randomUUID(), UUID.randomUUID(), viewer,
                MasterType.SALON_MASTER, salon, BookingStatus.COMPLETED, OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC),
                null, null, null, null, "Манікюр", "nails", true, UUID.randomUUID(), null, null);
        NoteBookingContext inactive = salonBooking(viewer, MasterType.SALON_MASTER, false);
        NoteBookingContext independent = booking(viewer, MasterType.INDEPENDENT_MASTER, null, BookingStatus.COMPLETED, NOW);

        assertThat(policy.isEditable(viewer, Role.SALON_MASTER, viewer, rotated)).as("rotated").isFalse();
        assertThat(policy.isEditable(viewer, Role.SALON_MASTER, viewer, inactive)).as("inactive row").isFalse();
        assertThat(policy.isEditable(viewer, Role.INDEPENDENT_MASTER, viewer, independent)).as("622").isTrue();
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

    @Test
    @DisplayName("D1 isWriter: a salon master still in the booking's salon writes; one rotated to another salon only keeps reading; independent unchanged")
    void should_notBeWriter_when_masterRotatedToAnotherSalon() {
        UUID actor = UUID.randomUUID();
        UUID salon = UUID.randomUUID();
        NoteBookingContext inSalon = new NoteBookingContext(UUID.randomUUID(), UUID.randomUUID(), actor,
                MasterType.SALON_MASTER, salon, BookingStatus.COMPLETED, OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC),
                null, null, null, null, "Манікюр", "nails", true, salon, null, null);
        NoteBookingContext rotated = new NoteBookingContext(inSalon.bookingId(), inSalon.masterId(), actor,
                MasterType.SALON_MASTER, salon, BookingStatus.COMPLETED, inSalon.startsAt(), null, null, null, null,
                "Манікюр", "nails", true, UUID.randomUUID(), null, null);
        NoteBookingContext independent = booking(actor, MasterType.INDEPENDENT_MASTER, null, BookingStatus.COMPLETED, NOW);

        assertThat(policy.isWriter(actor, inSalon)).isTrue();
        assertThat(policy.isWriter(actor, rotated)).isFalse();
        assertThat(policy.isPerformingMaster(actor, rotated)).as("reading own old notes stays allowed").isTrue();
        assertThat(policy.isWriter(actor, independent)).isTrue();
        assertThatThrownBy(() -> policy.requireWriter(actor, Role.SALON_MASTER, rotated))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("D8 isWriter: an inactive (deleted) salon takes no write; reading stays allowed")
    void should_notBeWriter_when_salonInactive() {
        UUID actor = UUID.randomUUID();
        UUID salon = UUID.randomUUID();
        NoteBookingContext inactive = new NoteBookingContext(UUID.randomUUID(), UUID.randomUUID(), actor,
                MasterType.SALON_MASTER, salon, BookingStatus.COMPLETED, OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC),
                null, null, null, null, "Манікюр", "nails", true, salon, null, null, false);

        assertThat(policy.isWriter(actor, inactive)).isFalse();
        assertThat(policy.isPerformingMaster(actor, inactive)).isTrue();
        assertThatThrownBy(() -> policy.requireWriter(actor, Role.SALON_MASTER, inactive))
                .isInstanceOf(NotFoundException.class);
    }
}
