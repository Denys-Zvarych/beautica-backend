package com.beautica.master.service;

import com.beautica.master.entity.DiscreteTime;
import com.beautica.master.entity.WeeklySchedule;
import com.beautica.master.entity.WorkingInterval;
import org.springframework.lang.Nullable;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Phase 581 rev. 2 (SCH-D12, option (f)): an immutable snapshot of a saved weekly template — its stored range
 * plus, per ISO weekday, the availability it grants (intervals and discrete times). Display-only day-window bounds
 * are deliberately NOT part of the snapshot. Both the "before" and "after" sides are built from persisted entity
 * state via {@link #of(WeeklySchedule)}, so the comparison sees exactly what was stored.
 */
record TemplateCoverage(LocalDate validFrom, @Nullable LocalDate validTo, Map<Integer, DayKey> days) {

    /** First create: no previous range, covers nothing, so every in-range date counts as newly covered. */
    static final TemplateCoverage NONE = new TemplateCoverage(null, null, Map.of());

    /** One weekday's availability; the empty key is "off". Sorted sets make comparison order-independent. */
    record DayKey(Set<TimeSpan> intervals, Set<LocalTime> times) {
        static final DayKey OFF = new DayKey(Set.of(), Set.of());
    }

    record TimeSpan(LocalTime start, LocalTime end) implements Comparable<TimeSpan> {
        @Override
        public int compareTo(TimeSpan other) {
            int byStart = start.compareTo(other.start);
            return byStart != 0 ? byStart : end.compareTo(other.end);
        }
    }

    static TemplateCoverage of(WeeklySchedule schedule) {
        Map<Integer, Set<TimeSpan>> intervals = new HashMap<>();
        for (WorkingInterval interval : schedule.getIntervals()) {
            intervals.computeIfAbsent(interval.getDayOfWeek(), d -> new TreeSet<>())
                    .add(new TimeSpan(interval.getStartTime(), interval.getEndTime()));
        }
        Map<Integer, Set<LocalTime>> times = new HashMap<>();
        for (DiscreteTime time : schedule.getDiscreteTimes()) {
            times.computeIfAbsent(time.getDayOfWeek(), d -> new TreeSet<>()).add(time.getSlotTime());
        }
        Map<Integer, DayKey> days = new HashMap<>();
        Set<Integer> weekdays = new java.util.HashSet<>(intervals.keySet());
        weekdays.addAll(times.keySet());
        for (int dow : weekdays) {
            days.put(dow, new DayKey(
                    intervals.getOrDefault(dow, Set.of()), times.getOrDefault(dow, Set.of())));
        }
        return new TemplateCoverage(schedule.getValidFrom(), schedule.getValidTo(), Map.copyOf(days));
    }

    /** Stored-range membership, unclamped; an open-ended template covers every later date. */
    boolean covers(LocalDate date) {
        if (validFrom == null || date.isBefore(validFrom)) {
            return false;
        }
        return validTo == null || !date.isAfter(validTo);
    }

    /** The weekday's key; a weekday absent from the template is off. */
    DayKey dayKey(int isoDayOfWeek) {
        return days.getOrDefault(isoDayOfWeek, DayKey.OFF);
    }

    /** True when {@code this} (the new template) changed the date versus {@code before}: weekday differs or newly covered. */
    boolean changedFor(TemplateCoverage before, LocalDate date) {
        int dow = date.getDayOfWeek().getValue();
        return !before.dayKey(dow).equals(dayKey(dow)) || !before.covers(date);
    }
}
