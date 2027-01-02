package com.beautica.booking.dto;

import com.beautica.booking.enums.BookingSource;
import com.beautica.booking.enums.BookingStatus;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Phase 772 — one booking of the visit behind a cancel token (a standalone booking is a visit of one).
 *
 * @param source   a visit: the header's
 * @param status   this item's own status
 * @param clientId the attached account, {@code null} for a guest booking
 */
public record GuestVisitItem(UUID bookingId, BookingSource source, BookingStatus status, OffsetDateTime startsAt,
                             UUID clientId) {
}
