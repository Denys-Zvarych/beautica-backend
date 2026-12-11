package com.beautica.clientnote.service;

import com.beautica.booking.enums.BookingStatus;
import com.beautica.clientnote.repository.NoteBookingContext;
import com.beautica.auth.Role;
import com.beautica.common.exception.ForbiddenException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.master.entity.MasterType;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * Phase 622 (D4, D10) / 624 (D1, D2, D7) — who may write and who may read a client note, and when a note may be created.
 *
 * <p><b>Write (D1).</b> Only the booking's PERFORMING master: the caller is the account of the booking's master row
 * (independent master on an independent booking; ACTIVE salon master or the owner via the owner-as-master row on a salon booking).
 * The controller's role gate is the primary guard. A salon owner who is not the performing master gets 403 (D7 — the
 * owner reads a salon master's note, never edits it); any other miss is a 404 (no existence leak).
 *
 * <p><b>Read (D2).</b> The author reads (and edits) their own; the SALON_OWNER reads every note of the salon (editable only
 * on own); the SALON_ADMIN reads every note whose booking's master row is not the owner's (never editable); a master reads
 * only their own. The owner/admin's management of the booking's salon is proved by the caller before these predicates.
 */
@Component
public class ClientNoteAccessPolicy {

    private static final String BOOKING_NOT_FOUND = "Booking not found";
    private static final String ACCESS_DENIED = "Access denied";

    /**
     * @throws ForbiddenException when {@code role} is SALON_OWNER and the owner is not the booking's writer (D7, S4/S7)
     * @throws NotFoundException  when the caller is not the booking's writer (any other role)
     */
    public void requireWriter(UUID actorId, Role role, NoteBookingContext booking) {
        if (isWriter(actorId, booking)) {
            return;
        }
        if (role == Role.SALON_OWNER) {
            throw new ForbiddenException(ACCESS_DENIED);
        }
        throw new NotFoundException(BOOKING_NOT_FOUND);
    }

    /** @throws NotFoundException when the caller is not the booking's performing master (the master read gate) */
    public void requirePerformingMaster(UUID actorId, NoteBookingContext booking) {
        if (!isPerformingMaster(actorId, booking)) {
            throw new NotFoundException(BOOKING_NOT_FOUND);
        }
    }

    /**
     * D1 — the caller's account is the booking's master row and that row is active; an independent master's booking has
     * no salon, a salon master's / the owner's has one.
     */
    public boolean isPerformingMaster(UUID actorId, NoteBookingContext booking) {
        if (actorId == null || !actorId.equals(booking.masterUserId())) {
            return false;
        }
        // 622 parity: an independent master's rule is unchanged (no active-row term); the salon rows must be active (D1).
        return booking.masterType() == MasterType.INDEPENDENT_MASTER
                ? booking.salonId() == null
                : booking.salonId() != null && booking.masterActive();
    }

    /**
     * D1 — WRITE gate: the performing master AND, for a salon booking, the master row is still in the booking's salon.
     * A deleted (inactive) salon takes no new write (D8). A master rotated to a sibling salon keeps reading their old notes ({@link #isPerformingMaster}) but no longer
     * writes on the old salon's bookings. An independent master's rule is unchanged (622).
     */
    public boolean isWriter(UUID actorId, NoteBookingContext booking) {
        return isPerformingMaster(actorId, booking)
                && (booking.masterType() == MasterType.INDEPENDENT_MASTER
                    || (booking.salonId().equals(booking.masterSalonId()) && booking.salonActive()));
    }

    /** D2 — whether {@code viewer} (already proven to manage the booking's salon when OWNER / ADMIN) may read this note. */
    public boolean canRead(UUID viewerId, Role role, @Nullable UUID authorUserId, NoteBookingContext booking) {
        if (viewerId != null && viewerId.equals(authorUserId)) {
            return true;
        }
        return switch (role) {
            case SALON_OWNER -> booking.salonId() != null;
            case SALON_ADMIN -> booking.salonId() != null && booking.masterType() != MasterType.SALON_OWNER;
            default -> false;
        };
    }

    /**
     * D2/D7 — only the author edits; the owner on a master's note and the admin never do. A salon author edits only while
     * they may still write it ({@link #isWriter}): a rotated / inactive master reads their old notes read-only (CLI-E20).
     * An independent master's rule is unchanged (622).
     */
    public boolean isEditable(UUID viewerId, Role role, @Nullable UUID authorUserId, NoteBookingContext booking) {
        if (role == Role.SALON_ADMIN || viewerId == null || !viewerId.equals(authorUserId)) {
            return false;
        }
        return booking.masterType() == MasterType.INDEPENDENT_MASTER || isWriter(viewerId, booking);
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
