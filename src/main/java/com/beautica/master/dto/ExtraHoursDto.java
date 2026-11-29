package com.beautica.master.dto;

import com.beautica.master.entity.WeekdayMode;

import java.time.LocalTime;
import java.util.List;

/**
 * Phase 561/562: one date's «додаткові години» as nested in {@link EffectiveDayResponse#extra()} — the stored
 * extras ALONE, never merged with the base. {@code mode} {@link WeekdayMode#INTERVAL} carries {@code intervals}
 * (sorted, merged windows) and an empty {@code times}; {@link WeekdayMode#EXPLICIT_TIMES} the reverse. Both
 * lists are never {@code null}. Wire format as {@link WorkIntervalDto}: {@code HH:mm:ss}.
 */
public record ExtraHoursDto(
        WeekdayMode mode,
        List<WorkIntervalDto> intervals,
        List<LocalTime> times
) {

    /** True when no window and no time is stored (such a row is never persisted; used for intent shapes). */
    public boolean isEmpty() {
        return (intervals == null || intervals.isEmpty()) && (times == null || times.isEmpty());
    }
}
