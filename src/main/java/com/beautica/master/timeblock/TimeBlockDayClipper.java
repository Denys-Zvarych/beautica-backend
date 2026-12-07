package com.beautica.master.timeblock;

import com.beautica.common.util.TimeSlotCalculator.TimeRange;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;

/**
 * Phase 611 — clips a calendar note to one civil day, so a multi-day note yields one busy range per covered day
 * (slot code stays per-day, SCH-D03). The day is {@code [day 00:00, day+1 00:00)} in {@code zone}, both bounds derived
 * with {@code atStartOfDay} so a DST day is 23 / 25 hours long rather than a fixed 24 (never {@code + 24h}). Pure.
 */
public final class TimeBlockDayClipper {

    private TimeBlockDayClipper() {
    }

    /** {@code [max(start, dayStart), min(end, dayEnd))}, or empty when the note does not overlap the day. */
    public static Optional<TimeRange> clip(TimeRange block, LocalDate day, ZoneId zone) {
        Instant dayStart = day.atStartOfDay(zone).toInstant();
        Instant dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant();
        Instant start = block.start().isAfter(dayStart) ? block.start() : dayStart;
        Instant end = block.end().isBefore(dayEnd) ? block.end() : dayEnd;
        return start.isBefore(end) ? Optional.of(new TimeRange(start, end)) : Optional.empty();
    }
}
