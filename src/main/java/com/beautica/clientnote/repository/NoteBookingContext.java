package com.beautica.clientnote.repository;

import com.beautica.booking.enums.BookingStatus;
import com.beautica.master.entity.MasterType;
import org.springframework.lang.Nullable;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Phase 622 — the scalar facts about one booking that the client-note rules need (ownership, write window, client
 * identity, display fields), read in ONE statement so no booking entity graph is loaded. Never serialised.
 *
 * @param masterUserId     the performing master's account, {@code null} for a detached master row
 * @param salonId          the booking's salon, {@code null} for an independent master's booking
 * @param clientId         the registered client, {@code null} for a guest / walk-in / detached booking
 * @param guestPhone       a guest's raw phone — used only to decide whether a guest identity exists, never returned
 * @param clientDetachedAt  set once the client erased their account (CLI-106: no note can be created any more)
 * @param categoryRaw      the service's category slug, normalised to {@code categoryKey} by the service layer
 * @param masterActive     the master row's {@code is_active} (Phase 624 D1: only an active row writes; D4 left-flag)
 * @param masterSalonId    the master row's CURRENT salon, {@code null} when independent / detached (D4: differs from the
 *                         note's salon once the master moved away)
 * @param salonActive      the booking's salon {@code is_active} (true when none): a deleted salon takes no new note (D8)
 * @param masterDetachedFirstName / masterDetachedLastName the V157 name snapshot of a detached master row (D4)
 */
public record NoteBookingContext(
        UUID bookingId,
        UUID masterId,
        @Nullable UUID masterUserId,
        MasterType masterType,
        @Nullable UUID salonId,
        BookingStatus status,
        OffsetDateTime startsAt,
        @Nullable UUID clientId,
        @Nullable String guestPhone,
        @Nullable Instant guestPiiAnonymisedAt,
        @Nullable Instant clientDetachedAt,
        String serviceName,
        @Nullable String categoryRaw,
        boolean masterActive,
        @Nullable UUID masterSalonId,
        @Nullable String masterDetachedFirstName,
        @Nullable String masterDetachedLastName,
        boolean salonActive
) {

    /** Phase 624 shape (before the salon-active flag): the salon, if any, is active. */
    public NoteBookingContext(UUID bookingId, UUID masterId, @Nullable UUID masterUserId, MasterType masterType,
                              @Nullable UUID salonId, BookingStatus status, OffsetDateTime startsAt,
                              @Nullable UUID clientId, @Nullable String guestPhone,
                              @Nullable Instant guestPiiAnonymisedAt, @Nullable Instant clientDetachedAt,
                              String serviceName, @Nullable String categoryRaw, boolean masterActive,
                              @Nullable UUID masterSalonId, @Nullable String masterDetachedFirstName,
                              @Nullable String masterDetachedLastName) {
        this(bookingId, masterId, masterUserId, masterType, salonId, status, startsAt, clientId, guestPhone,
                guestPiiAnonymisedAt, clientDetachedAt, serviceName, categoryRaw, masterActive, masterSalonId,
                masterDetachedFirstName, masterDetachedLastName, true);
    }

    /** Phase 622 shape: an active master row on the booking's own salon, no detach snapshot. */
    public NoteBookingContext(UUID bookingId, UUID masterId, @Nullable UUID masterUserId, MasterType masterType,
                              @Nullable UUID salonId, BookingStatus status, OffsetDateTime startsAt,
                              @Nullable UUID clientId, @Nullable String guestPhone,
                              @Nullable Instant guestPiiAnonymisedAt, @Nullable Instant clientDetachedAt,
                              String serviceName, @Nullable String categoryRaw) {
        this(bookingId, masterId, masterUserId, masterType, salonId, status, startsAt, clientId, guestPhone,
                guestPiiAnonymisedAt, clientDetachedAt, serviceName, categoryRaw, true, salonId, null, null, true);
    }

    /** {@code true} when the booking still names a client the provider can list notes for (CLI-99 identity). */
    public boolean hasClientIdentity() {
        return clientId != null || (guestPhone != null && guestPiiAnonymisedAt == null);
    }

    @Override
    public String toString() {
        return "NoteBookingContext[bookingId=" + bookingId + "]";
    }
}
