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
        @Nullable String categoryRaw
) {

    /** {@code true} when the booking still names a client the provider can list notes for (CLI-99 identity). */
    public boolean hasClientIdentity() {
        return clientId != null || (guestPhone != null && guestPiiAnonymisedAt == null);
    }

    @Override
    public String toString() {
        return "NoteBookingContext[bookingId=" + bookingId + "]";
    }
}
