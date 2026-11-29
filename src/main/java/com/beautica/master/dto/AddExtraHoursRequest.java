package com.beautica.master.dto;

import com.beautica.master.entity.WeekdayMode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalTime;
import java.util.List;

/**
 * Phase 561: body of {@code POST /masters/{masterId}/extra-hours/{date}/add} — the booking-flow editor's
 * «Зберегти». The server stores only {@code requested − base} (SCH-43). Exactly one of {@code intervals}
 * (mode INTERVAL) or {@code times} (mode EXPLICIT_TIMES) is non-empty. Both lists carry the element-level
 * {@code @NotNull} for the same reason {@link ScheduleOverrideRequest} does (the {@code @Valid} cascade skips
 * null elements). Per-window rules (≥ 15 min, 5-minute boundaries, inside the day) are enforced in the service.
 */
public record AddExtraHoursRequest(
        @NotNull(message = "Mode is required")
        WeekdayMode mode,

        @Valid
        @Size(max = 6, message = "Extra hours may have at most 6 intervals")
        List<@NotNull(message = "An interval must not be null") WorkIntervalDto> intervals,

        @Size(max = 24, message = "Extra hours may have at most 24 discrete times")
        List<@NotNull(message = "A discrete time must not be null") LocalTime> times
) {

    @AssertTrue(message = "INTERVAL carries a non-empty intervals list and no times; "
            + "EXPLICIT_TIMES carries a non-empty times list and no intervals")
    public boolean isModeConsistent() {
        return isModeConsistent(mode, intervals, times, false);
    }

    /**
     * Shared by {@link ExtraHoursRequest}. {@code allowEmpty} lets the conflict-preview shape express
     * "remove the extras" as an empty set.
     */
    static boolean isModeConsistent(
            WeekdayMode mode, List<WorkIntervalDto> intervals, List<LocalTime> times, boolean allowEmpty) {
        boolean hasIntervals = intervals != null && !intervals.isEmpty();
        boolean hasTimes = times != null && !times.isEmpty();
        if (!hasIntervals && !hasTimes) {
            return allowEmpty;
        }
        WeekdayMode effective = mode != null ? mode : WeekdayMode.INTERVAL;
        return switch (effective) {
            case INTERVAL -> hasIntervals && !hasTimes;
            case EXPLICIT_TIMES -> hasTimes && !hasIntervals;
        };
    }
}
