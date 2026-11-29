package com.beautica.master.dto;

import com.beautica.master.entity.WeekdayMode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/**
 * Phase 561: body of {@code POST /masters/{masterId}/extra-hours/conflicts} — the INTENDED extras of one date
 * (an empty set means "remove the extras"). Writes nothing; answers with the same
 * {@link OverrideConflictPreviewResponse} as {@code POST /overrides/conflicts}. {@code mode} {@code null} =
 * INTERVAL, mirroring {@link OverrideConflictQueryRequest}.
 */
public record ExtraHoursConflictQueryRequest(
        @NotNull(message = "Date is required")
        LocalDate date,

        WeekdayMode mode,

        @Valid
        @Size(max = 6, message = "Extra hours may have at most 6 intervals")
        List<@NotNull(message = "An interval must not be null") WorkIntervalDto> intervals,

        @Size(max = 24, message = "Extra hours may have at most 24 discrete times")
        List<@NotNull(message = "A discrete time must not be null") LocalTime> times
) {

    public WeekdayMode effectiveMode() {
        return mode != null ? mode : WeekdayMode.INTERVAL;
    }

    @AssertTrue(message = "INTERVAL carries only intervals; EXPLICIT_TIMES carries only times; "
            + "an empty set means remove")
    public boolean isModeConsistent() {
        return AddExtraHoursRequest.isModeConsistent(mode, intervals, times, true);
    }
}
