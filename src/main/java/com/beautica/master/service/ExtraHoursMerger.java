package com.beautica.master.service;

import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.ExtraHoursDto;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.WeekdayMode;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

/**
 * Phase 562: THE one place that merges a date's BASE availability with its extra hours (SCH-46). Pure and
 * stateless — no Spring, no clock, no repository — so the merge table is unit-testable cell by cell and every
 * consumer (provider effective schedule, week view, client {@code /slots} and {@code /working-days}, staff
 * booking guard, override conflict scan) reads the same answer.
 *
 * <p><b>Merge table</b> ({@code B} = base, {@code X} = extras):
 * <ul>
 *   <li>B none / day off, X windows — X windows alone; X times — X times alone.</li>
 *   <li>B windows ∪ X windows — an X window absorbs every base window (and X window) it overlaps or touches,
 *       transitively; the 30-minute grid then restarts at each MERGED window start, and a base break an X
 *       window covers is open. Base windows no X window touches are left exactly as stored (so a date
 *       without extras resolves byte-for-byte as before).</li>
 *   <li>B times ∪ X times — the deduplicated, sorted union.</li>
 *   <li>Mixed (windows on one side, times on the other, reachable only after a later base change) — both
 *       parts are kept; callers run each part's own calculator and union the starts. Nothing is converted.</li>
 * </ul>
 * Caps (≤ 6 windows / ≤ 24 times) are a write-time concern of {@code ScheduleExtraHoursService}; this class
 * never truncates.
 */
public final class ExtraHoursMerger {

    private static final Comparator<WorkIntervalDto> BY_START =
            Comparator.comparing(WorkIntervalDto::startTime).thenComparing(WorkIntervalDto::endTime);

    private ExtraHoursMerger() {
    }

    /**
     * The merged availability of one date: {@code intervals} are the real INTERVAL windows (grid parts), never
     * a window derived from {@code times}; {@code times} are the declared start times. Either may be empty.
     */
    public record AvailableDay(List<WorkIntervalDto> intervals, List<LocalTime> times) {

        public AvailableDay {
            intervals = List.copyOf(intervals);
            times = List.copyOf(times);
        }

        public boolean isEmpty() {
            return intervals.isEmpty() && times.isEmpty();
        }
    }

    /** The BASE parts of a resolved day: real windows (none for an EXPLICIT_TIMES day) and declared times. */
    public static AvailableDay baseOf(EffectiveDayResponse day) {
        List<LocalTime> times = day.times() == null ? List.of() : day.times();
        List<WorkIntervalDto> windows = times.isEmpty() ? day.intervals() : List.of();
        return new AvailableDay(windows, times);
    }

    /** {@code base ∪ extra} — see the class javadoc. A {@code null}/empty {@code extra} returns the base as is. */
    public static AvailableDay merge(AvailableDay base, ExtraHoursDto extra) {
        if (extra == null || extra.isEmpty()) {
            return base;
        }
        if (extra.mode() == WeekdayMode.EXPLICIT_TIMES) {
            TreeSet<LocalTime> union = new TreeSet<>(base.times());
            union.addAll(extra.times());
            return new AvailableDay(base.intervals(), List.copyOf(union));
        }
        return new AvailableDay(absorb(base.intervals(), extra.intervals()), base.times());
    }

    /**
     * {@code day} with its extras applied: BASE fields ({@code intervals}, {@code times}, {@code source}, window)
     * untouched; the new {@code extra} and the merged {@code available*} view filled in. With no extras the day
     * is returned unchanged (its {@code available*} already equal its base).
     */
    public static EffectiveDayResponse apply(EffectiveDayResponse day, ExtraHoursDto extra) {
        if (extra == null || extra.isEmpty()) {
            return day;
        }
        AvailableDay merged = merge(baseOf(day), extra);
        return new EffectiveDayResponse(day.date(), day.source(), day.intervals(), day.times(),
                day.windowStart(), day.windowEnd(), extra, displayIntervals(merged), merged.times(),
                merged.intervals());
    }

    /**
     * Server truth for shading and the header range: the real windows, plus — when the day declares times —
     * the single derived window {@code [min..max]} of those times (the same convention as the base
     * {@code intervals} of an EXPLICIT_TIMES day).
     */
    static List<WorkIntervalDto> displayIntervals(AvailableDay merged) {
        List<WorkIntervalDto> display = new ArrayList<>(merged.intervals());
        if (!merged.times().isEmpty()) {
            display.add(new WorkIntervalDto(merged.times().get(0), merged.times().get(merged.times().size() - 1)));
        }
        display.sort(BY_START);
        return List.copyOf(display);
    }

    /**
     * Each {@code extra} window absorbs every window of {@code base} (and of the result so far) that overlaps
     * or touches it, transitively. Base windows no extra touches stay as stored.
     */
    private static List<WorkIntervalDto> absorb(List<WorkIntervalDto> base, List<WorkIntervalDto> extra) {
        List<WorkIntervalDto> result = new ArrayList<>(base);
        for (WorkIntervalDto added : sorted(extra)) {
            LocalTime start = added.startTime();
            LocalTime end = added.endTime();
            boolean grew = true;
            while (grew) {
                grew = false;
                for (int i = 0; i < result.size(); i++) {
                    WorkIntervalDto other = result.get(i);
                    if (!other.startTime().isAfter(end) && !other.endTime().isBefore(start)) {
                        start = min(start, other.startTime());
                        end = max(end, other.endTime());
                        result.remove(i);
                        grew = true;
                        break;
                    }
                }
            }
            result.add(new WorkIntervalDto(start, end));
        }
        result.sort(BY_START);
        return List.copyOf(result);
    }

    /** Sorted windows with overlapping or touching ones merged (the canonical stored form of an extras set). */
    public static List<WorkIntervalDto> canonical(List<WorkIntervalDto> windows) {
        return absorb(List.of(), windows);
    }

    /**
     * {@code requested − base} on windows: the parts of each requested window that no base window covers.
     * The result is canonical (sorted, overlapping/touching parts merged).
     */
    public static List<WorkIntervalDto> subtract(List<WorkIntervalDto> requested, List<WorkIntervalDto> base) {
        List<WorkIntervalDto> remaining = new ArrayList<>();
        for (WorkIntervalDto window : canonical(requested)) {
            List<WorkIntervalDto> pieces = new ArrayList<>(List.of(window));
            for (WorkIntervalDto covered : sorted(base)) {
                List<WorkIntervalDto> next = new ArrayList<>();
                for (WorkIntervalDto piece : pieces) {
                    next.addAll(cut(piece, covered));
                }
                pieces = next;
            }
            remaining.addAll(pieces);
        }
        return canonical(remaining);
    }

    /** {@code requested − base} on declared times: sorted, deduplicated. */
    public static List<LocalTime> subtractTimes(List<LocalTime> requested, List<LocalTime> base) {
        TreeSet<LocalTime> remaining = new TreeSet<>(requested);
        remaining.removeAll(base);
        return List.copyOf(remaining);
    }

    private static List<WorkIntervalDto> cut(WorkIntervalDto piece, WorkIntervalDto covered) {
        if (!covered.startTime().isBefore(piece.endTime()) || !covered.endTime().isAfter(piece.startTime())) {
            return List.of(piece);
        }
        List<WorkIntervalDto> parts = new ArrayList<>(2);
        if (covered.startTime().isAfter(piece.startTime())) {
            parts.add(new WorkIntervalDto(piece.startTime(), covered.startTime()));
        }
        if (covered.endTime().isBefore(piece.endTime())) {
            parts.add(new WorkIntervalDto(covered.endTime(), piece.endTime()));
        }
        return parts;
    }

    private static List<WorkIntervalDto> sorted(List<WorkIntervalDto> windows) {
        return windows.stream().sorted(BY_START).toList();
    }

    private static LocalTime min(LocalTime a, LocalTime b) {
        return a.isBefore(b) ? a : b;
    }

    private static LocalTime max(LocalTime a, LocalTime b) {
        return a.isAfter(b) ? a : b;
    }
}
