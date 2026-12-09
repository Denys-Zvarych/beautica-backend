package com.beautica.clientnote.service;

import com.beautica.booking.enums.BookingStatus;
import com.beautica.clientnote.repository.NoteBookingContext;
import com.beautica.common.exception.NotFoundException;
import com.beautica.master.entity.MasterType;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * Phase 622 (D4, D10) — who may write a client note and when. In this release the author is the caller AND the caller
 * is the INDEPENDENT_MASTER who owns the booking's master row; the salon stage (624) widens {@link #isOwner} only. The
 * controller's role gate ({@code hasRole('INDEPENDENT_MASTER')}) is the primary guard; this is the ownership gate, and a
 * miss is a 404 (no existence leak).
 */
@Component
public class ClientNoteAccessPolicy {

    private static final String BOOKING_NOT_FOUND = "Booking not found";

    /** @throws NotFoundException when the booking is not an independent-master booking of {@code actorId} */
    public void requireOwner(UUID actorId, NoteBookingContext booking) {
        if (!isOwner(actorId, booking)) {
            throw new NotFoundException(BOOKING_NOT_FOUND);
        }
    }

    public boolean isOwner(UUID actorId, NoteBookingContext booking) {
        return actorId != null
                && actorId.equals(booking.masterUserId())
                && booking.masterType() == MasterType.INDEPENDENT_MASTER
                && booking.salonId() == null;
    }

    /**
     * D4 — a note may be CREATED once the booking is {@code COMPLETED}, or {@code CONFIRMED} with {@code startsAt <= now}
     * (the moment «Завершити» appears), and never on a booking whose client was erased/detached or whose guest PII was
     * anonymised (CLI-106; a walk-in with no phone stays writable — this is NOT {@code hasClientIdentity()}). Editing and
     * deleting are not window-bound.
     */
    public boolean canCreate(NoteBookingContext booking, Instant now) {
        if (booking.clientDetachedAt() != null || booking.guestPiiAnonymisedAt() != null) {
            return false;
        }
        BookingStatus status = booking.status();
        return status == BookingStatus.COMPLETED
                || (status == BookingStatus.CONFIRMED && !booking.startsAt().toInstant().isAfter(now));
    }
}
