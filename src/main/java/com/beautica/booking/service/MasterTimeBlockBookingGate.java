package com.beautica.booking.service;

import com.beautica.booking.repository.BookingRepository;
import com.beautica.booking.repository.OverrideConflictCandidate;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.TimeBlockBookingConflictException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.beautica.common.TimeZones;

/**
 * Phase 611 — the booking-side half of a master calendar-note write (SCH-72/73): the SAME per-master advisory lock every
 * booking write takes (so a booking and a note cannot both win a race) and the list of bookings that hold their slot
 * inside the note's range (same status set and overlap shape as the post-lock create check). Lives in the booking
 * package so the master package never touches {@link BookingRepository}.
 */
@Component
@RequiredArgsConstructor
public class MasterTimeBlockBookingGate {

    /** Row cap on the 409 body — a note over a whole holiday still answers with a bounded list. */
    static final int MAX_LISTED_CONFLICTS = 50;

    private final BookingRepository bookingRepository;

    /** Takes the per-master advisory lock (salt 0) with the 3 s lock-wait bound; held to transaction end. */
    public void lockMaster(UUID masterId) {
        if (bookingRepository.acquireAdvisoryLockWithTimeout(masterId) == null) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "Advisory lock acquisition failed");
        }
    }

    /** @throws TimeBlockBookingConflictException (409) when any booking holding its slot overlaps the range */
    public void assertNoHeldBooking(UUID masterId, Instant startsAt, Instant endsAt) {
        List<OverrideConflictCandidate> held = bookingRepository.findConfirmedOverlappingForTimeBlock(
                masterId,
                OffsetDateTime.ofInstant(startsAt, TimeZones.KYIV),
                OffsetDateTime.ofInstant(endsAt, TimeZones.KYIV),
                PageRequest.of(0, MAX_LISTED_CONFLICTS));
        if (!held.isEmpty()) {
            throw new TimeBlockBookingConflictException(held.stream()
                    .map(c -> new TimeBlockBookingConflictException.Conflict(
                            c.bookingId(), c.startsAt(), c.endsAt(), c.serviceName(), c.clientDisplayName()))
                    .toList());
        }
    }
}
