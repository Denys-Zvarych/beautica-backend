package com.beautica.booking.repository;

import java.util.UUID;

/**
 * One master's CONFIRMED {@code [startsAt, endsAt)} ranges — the row of
 * {@link BookingRepository#findActiveTimeRangesByMasterIdsInRange}. {@code starts[i]} and
 * {@code ends[i]} belong to the same booking, both in microseconds since the epoch, ordered by start.
 * A native interface projection with one row (one proxy) per master, not per booking.
 */
public interface BookingMasterTimeRanges {

    UUID getMasterId();

    Long[] getStarts();

    Long[] getEnds();
}
