package com.beautica.master.dto;

import com.beautica.master.entity.WeekdayMode;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/**
 * Phase 561: one date's stored extra hours ({@code GET /extra-hours}, {@code PUT /extra-hours/{date}}) —
 * the extras alone, as the schedule screen lists them. {@code intervals}/{@code times} are never {@code null}.
 */
public record ExtraHoursResponse(
        LocalDate date,
        WeekdayMode mode,
        List<WorkIntervalDto> intervals,
        List<LocalTime> times
) {
}
