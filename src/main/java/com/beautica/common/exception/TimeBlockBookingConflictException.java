package com.beautica.common.exception;

import org.springframework.http.HttpStatus;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Phase 611 (SCH-73) — a master calendar-note write overlaps a booking that holds its slot. 409 with
 * {@code data = {"code":"TIME_BLOCK_BOOKING_CONFLICT","conflicts":[…]}}; nothing was cancelled or changed.
 */
public class TimeBlockBookingConflictException extends BusinessException {

    public static final String ERROR_CODE = "TIME_BLOCK_BOOKING_CONFLICT";

    /** One conflicting booking, as shown to the provider who owns the calendar. */
    public record Conflict(UUID bookingId, OffsetDateTime startsAt, OffsetDateTime endsAt,
                           String serviceName, String clientDisplayName) {
    }

    private final transient List<Conflict> conflicts;

    public TimeBlockBookingConflictException(List<Conflict> conflicts) {
        super(HttpStatus.CONFLICT, "Time block overlaps an existing booking");
        this.conflicts = List.copyOf(conflicts);
    }

    public List<Conflict> getConflicts() {
        return conflicts;
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
