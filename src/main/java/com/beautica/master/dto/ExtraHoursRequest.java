package com.beautica.master.dto;

import com.beautica.master.entity.WeekdayMode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalTime;
import java.util.List;

/**
 * Phase 561: body of {@code PUT /masters/{masterId}/extra-hours/{date}} — replaces the date's extras exactly
 * (the schedule-screen edit, which shows the extras alone). Removing every hour is {@code DELETE}, so the set
 * must be non-empty here. {@code cancelOverlapping} is the SCH-21 consent flag, exactly as on the override
 * write: without it a 409 reports the confirmed bookings the shrink would strand.
 */
public record ExtraHoursRequest(
        @NotNull(message = "Mode is required")
        WeekdayMode mode,

        @Valid
        @Size(max = 6, message = "Extra hours may have at most 6 intervals")
        List<@NotNull(message = "An interval must not be null") WorkIntervalDto> intervals,

        @Size(max = 24, message = "Extra hours may have at most 24 discrete times")
        List<@NotNull(message = "A discrete time must not be null") LocalTime> times,

        boolean cancelOverlapping
) {

    @AssertTrue(message = "INTERVAL carries a non-empty intervals list and no times; "
            + "EXPLICIT_TIMES carries a non-empty times list and no intervals")
    public boolean isModeConsistent() {
        return AddExtraHoursRequest.isModeConsistent(mode, intervals, times, false);
    }
}
