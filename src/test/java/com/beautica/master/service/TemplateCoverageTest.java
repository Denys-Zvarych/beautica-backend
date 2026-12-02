package com.beautica.master.service;

import com.beautica.master.entity.DiscreteTime;
import com.beautica.master.entity.WeeklySchedule;
import com.beautica.master.entity.WeeklyScheduleDayWindow;
import com.beautica.master.entity.WorkingInterval;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TemplateCoverageTest {

    private static final LocalDate FROM = LocalDate.of(2026, 12, 7);
    private static final LocalDate TO = LocalDate.of(2026, 12, 31);
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 14);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 12, 15);

    private static WorkingInterval interval(int dow, int startH, int endH) {
        return WorkingInterval.builder().dayOfWeek(dow)
                .startTime(LocalTime.of(startH, 0)).endTime(LocalTime.of(endH, 0)).build();
    }

    private static DiscreteTime time(int dow, int hour) {
        return DiscreteTime.builder().dayOfWeek(dow).slotTime(LocalTime.of(hour, 0)).build();
    }

    private static WeeklySchedule schedule(LocalDate from, LocalDate to,
                                           List<WorkingInterval> intervals, List<DiscreteTime> times) {
        return WeeklySchedule.builder().validFrom(from).validTo(to)
                .intervals(new ArrayList<>(intervals)).discreteTimes(new LinkedHashSet<>(times)).build();
    }

    private static TemplateCoverage of(List<WorkingInterval> intervals, List<DiscreteTime> times) {
        return TemplateCoverage.of(schedule(FROM, TO, intervals, times));
    }

    @Test
    @DisplayName("should_reportNoChange_when_sameIntervalsInDifferentOrder")
    void should_reportNoChange_when_sameIntervalsInDifferentOrder() {
        var before = of(List.of(interval(1, 9, 12), interval(1, 13, 18)), List.of());
        var after = of(List.of(interval(1, 13, 18), interval(1, 9, 12)), List.of());

        assertThat(after.changedFor(before, MONDAY)).isFalse();
    }

    @Test
    @DisplayName("should_reportChange_when_oneIntervalEndChanges")
    void should_reportChange_when_oneIntervalEndChanges() {
        var before = of(List.of(interval(1, 9, 17)), List.of());
        var after = of(List.of(interval(1, 9, 18)), List.of());

        assertThat(after.changedFor(before, MONDAY)).isTrue();
        assertThat(after.changedFor(before, TUESDAY)).isFalse();
    }

    @Test
    @DisplayName("should_reportChange_when_weekdayFlipsBetweenWorkingAndOff")
    void should_reportChange_when_weekdayFlipsBetweenWorkingAndOff() {
        var working = of(List.of(interval(1, 9, 17)), List.of());
        var off = of(List.of(), List.of());

        assertThat(off.changedFor(working, MONDAY)).isTrue();
        assertThat(working.changedFor(off, MONDAY)).isTrue();
    }

    @Test
    @DisplayName("should_reportChange_when_modeFlipsToExplicitTimes")
    void should_reportChange_when_modeFlipsToExplicitTimes() {
        var before = of(List.of(interval(1, 9, 10)), List.of());
        var after = of(List.of(), List.of(time(1, 9)));

        assertThat(after.changedFor(before, MONDAY)).isTrue();
    }

    @Test
    @DisplayName("should_reportChange_when_discreteTimeAdded")
    void should_reportChange_when_discreteTimeAdded() {
        var before = of(List.of(), List.of(time(1, 9)));
        var after = of(List.of(), List.of(time(1, 9), time(1, 10)));

        assertThat(after.changedFor(before, MONDAY)).isTrue();
    }

    @Test
    @DisplayName("should_reportNoChange_when_onlyDayWindowBoundsChange")
    void should_reportNoChange_when_onlyDayWindowBoundsChange() {
        WeeklySchedule a = schedule(FROM, TO, List.of(interval(1, 9, 12)), List.of());
        a.getDayWindows().add(WeeklyScheduleDayWindow.builder().dayOfWeek(1)
                .windowStart(LocalTime.of(8, 0)).windowEnd(LocalTime.of(18, 0)).build());
        WeeklySchedule b = schedule(FROM, TO, List.of(interval(1, 9, 12)), List.of());
        b.getDayWindows().add(WeeklyScheduleDayWindow.builder().dayOfWeek(1)
                .windowStart(LocalTime.of(7, 0)).windowEnd(LocalTime.of(20, 0)).build());

        assertThat(TemplateCoverage.of(b).changedFor(TemplateCoverage.of(a), MONDAY)).isFalse();
    }

    @Test
    @DisplayName("should_treatAbsentWeekdayAsOff_when_comparedWithEmpty")
    void should_treatAbsentWeekdayAsOff_when_comparedWithEmpty() {
        var absent = of(List.of(interval(2, 9, 12)), List.of());
        var other = of(List.of(interval(2, 9, 12)), List.of());

        assertThat(absent.dayKey(1)).isEqualTo(TemplateCoverage.DayKey.OFF);
        assertThat(other.changedFor(absent, MONDAY)).isFalse();
    }

    @Test
    @DisplayName("should_coverInclusiveBounds_when_rangeIsBounded")
    void should_coverInclusiveBounds_when_rangeIsBounded() {
        var coverage = of(List.of(), List.of());

        assertThat(coverage.covers(FROM)).isTrue();
        assertThat(coverage.covers(TO)).isTrue();
        assertThat(coverage.covers(FROM.minusDays(1))).isFalse();
        assertThat(coverage.covers(TO.plusDays(1))).isFalse();
    }

    @Test
    @DisplayName("should_coverFarFuture_when_rangeIsOpenEnded")
    void should_coverFarFuture_when_rangeIsOpenEnded() {
        var coverage = TemplateCoverage.of(schedule(FROM, null, List.of(), List.of()));

        assertThat(coverage.covers(LocalDate.of(2040, 1, 1))).isTrue();
    }

    @Test
    @DisplayName("should_coverNothing_when_coverageIsNone")
    void should_coverNothing_when_coverageIsNone() {
        assertThat(TemplateCoverage.NONE.covers(MONDAY)).isFalse();
    }

    @Test
    @DisplayName("should_reportChange_when_dateIsUncoveredButWeekdayUnchanged")
    void should_reportChange_when_dateIsUncoveredButWeekdayUnchanged() {
        var before = TemplateCoverage.of(schedule(FROM, MONDAY.minusDays(1), List.of(interval(1, 9, 12)), List.of()));
        var after = of(List.of(interval(1, 9, 12)), List.of());

        assertThat(after.changedFor(before, MONDAY)).isTrue();
    }

    @Test
    @DisplayName("should_reportNoChange_when_dateCoveredAndWeekdayUnchanged")
    void should_reportNoChange_when_dateCoveredAndWeekdayUnchanged() {
        var before = of(List.of(interval(1, 9, 12)), List.of());
        var after = of(List.of(interval(1, 9, 12)), List.of());

        assertThat(after.changedFor(before, MONDAY)).isFalse();
    }
}
