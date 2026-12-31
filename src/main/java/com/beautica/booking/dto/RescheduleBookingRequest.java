package com.beautica.booking.dto;

import jakarta.validation.constraints.NotNull;

import java.time.OffsetDateTime;

/**
 * Request to move a {@code CONFIRMED} booking to a new time.
 *
 * <p>Only presence is checked here. The lead-time floor (≥15 min ahead for a client: too close or past is a
 * 409; a provider may not send a past start: 400) and the horizon cap (app.booking.max-days-ahead, 730 by
 * default: 400) are enforced in {@code BookingService.rescheduleBooking} via the shared {@code validateStartsAt}
 * path so the reschedule and create flows apply identical bounds.
 *
 * @param allowClientOverlap explicit, client-supplied opt-in (product decision 2026-08-22,
 *   widened 2026-08-26 to every booking write path) to allow the new window to overlap the
 *   client's OWN other {@code CONFIRMED} booking(s). Same contract as
 *   {@link CreateBookingRequest#allowClientOverlap()}: defaults to {@code false} (a primitive
 *   {@code boolean}, so an absent field on the wire deserializes to {@code false} and every
 *   existing caller is byte-for-byte unaffected). When {@code true}, ONLY
 *   {@code BookingService#rescheduleBooking}'s {@code assertNoClientConflictExcluding} self-conflict
 *   check is skipped — the master-scoped {@code existsOverlapExcluding} check and the DB-level
 *   {@code no_overlapping_bookings} EXCLUDE constraint (which protect a DIFFERENT client's booking
 *   on the same master slot) still run exactly as before and can never be bypassed by this flag.
 */
public record RescheduleBookingRequest(
        @NotNull
        OffsetDateTime newStartsAt,

        boolean allowClientOverlap
) {
}
