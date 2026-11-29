package com.beautica.master.service;

import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.EffectiveDaySource;
import com.beautica.master.dto.ExtraHoursDto;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.master.service.ExtraHoursMerger.AvailableDay;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ExtraHoursMerger — base ∪ extras (B562 merge table, SCH-46)")
class ExtraHoursMergerTest {

    private static final LocalDate DATE = LocalDate.of(2027, 3, 10);

    private static WorkIntervalDto w(int fromH, int fromM, int toH, int toM) {
        return new WorkIntervalDto(LocalTime.of(fromH, fromM), LocalTime.of(toH, toM));
    }

    private static ExtraHoursDto windows(WorkIntervalDto... windows) {
        return new ExtraHoursDto(WeekdayMode.INTERVAL, List.of(windows), List.of());
    }

    private static ExtraHoursDto times(LocalTime... times) {
        return new ExtraHoursDto(WeekdayMode.EXPLICIT_TIMES, List.of(), List.of(times));
    }

    private static AvailableDay baseWindows(WorkIntervalDto... windows) {
        return new AvailableDay(List.of(windows), List.of());
    }

    private static AvailableDay baseTimes(LocalTime... times) {
        return new AvailableDay(List.of(), List.of(times));
    }

    @Test
    @DisplayName("should offer extra windows alone when base is empty")
    void should_offerExtraWindowsAlone_when_baseIsEmpty() {
        AvailableDay merged = ExtraHoursMerger.merge(baseWindows(), windows(w(10, 0, 11, 30)));

        assertThat(merged.intervals()).containsExactly(w(10, 0, 11, 30));
        assertThat(merged.times()).isEmpty();
    }

    @Test
    @DisplayName("should offer extra times alone when base is empty")
    void should_offerExtraTimesAlone_when_baseIsEmpty() {
        AvailableDay merged = ExtraHoursMerger.merge(baseWindows(), times(LocalTime.of(15, 0), LocalTime.of(12, 0)));

        assertThat(merged.times()).containsExactly(LocalTime.of(12, 0), LocalTime.of(15, 0));
        assertThat(merged.intervals()).isEmpty();
    }

    @Test
    @DisplayName("should merge into one window when extra window touches base window end")
    void should_mergeIntoOneWindow_when_extraWindowTouchesBaseWindowEnd() {
        AvailableDay merged = ExtraHoursMerger.merge(baseWindows(w(9, 0, 18, 0)), windows(w(18, 0, 19, 30)));

        assertThat(merged.intervals()).containsExactly(w(9, 0, 19, 30));
    }

    @Test
    @DisplayName("should keep disjoint extra window separate when it does not touch the base")
    void should_keepDisjointExtraWindowSeparate_when_itDoesNotTouchTheBase() {
        AvailableDay merged = ExtraHoursMerger.merge(baseWindows(w(9, 0, 18, 0)), windows(w(18, 15, 19, 45)));

        assertThat(merged.intervals()).containsExactly(w(9, 0, 18, 0), w(18, 15, 19, 45));
    }

    @Test
    @DisplayName("should open the break when extra window covers a base break")
    void should_openTheBreak_when_extraWindowCoversABaseBreak() {
        AvailableDay merged = ExtraHoursMerger.merge(
                baseWindows(w(9, 0, 13, 0), w(14, 0, 18, 0)), windows(w(13, 0, 14, 0)));

        assertThat(merged.intervals()).containsExactly(w(9, 0, 18, 0));
    }

    @Test
    @DisplayName("should keep break closed when extra window does not reach it")
    void should_keepBreakClosed_when_extraWindowDoesNotReachIt() {
        AvailableDay merged = ExtraHoursMerger.merge(
                baseWindows(w(9, 0, 13, 0), w(14, 0, 18, 0)), windows(w(18, 0, 19, 0)));

        assertThat(merged.intervals()).containsExactly(w(9, 0, 13, 0), w(14, 0, 19, 0));
    }

    @Test
    @DisplayName("should leave untouched base windows as stored when they touch each other but no extra")
    void should_leaveUntouchedBaseWindowsAsStored_when_theyTouchEachOtherButNoExtra() {
        AvailableDay merged = ExtraHoursMerger.merge(
                baseWindows(w(9, 0, 12, 0), w(12, 0, 15, 0)), windows(w(17, 0, 18, 0)));

        assertThat(merged.intervals()).containsExactly(w(9, 0, 12, 0), w(12, 0, 15, 0), w(17, 0, 18, 0));
    }

    @Test
    @DisplayName("should absorb several base windows when one extra window bridges them")
    void should_absorbSeveralBaseWindows_when_oneExtraWindowBridgesThem() {
        AvailableDay merged = ExtraHoursMerger.merge(
                baseWindows(w(9, 0, 11, 0), w(12, 0, 14, 0)), windows(w(10, 0, 12, 30)));

        assertThat(merged.intervals()).containsExactly(w(9, 0, 14, 0));
    }

    @Test
    @DisplayName("should return deduped sorted union when explicit on explicit")
    void should_returnDedupedSortedUnion_when_explicitOnExplicit() {
        AvailableDay merged = ExtraHoursMerger.merge(
                baseTimes(LocalTime.of(10, 0), LocalTime.of(12, 0)),
                times(LocalTime.of(12, 0), LocalTime.of(15, 0)));

        assertThat(merged.times()).containsExactly(LocalTime.of(10, 0), LocalTime.of(12, 0), LocalTime.of(15, 0));
        assertThat(merged.intervals()).isEmpty();
    }

    @Test
    @DisplayName("should keep both parts when base windows meet extra times")
    void should_keepBothParts_when_baseWindowsMeetExtraTimes() {
        AvailableDay merged = ExtraHoursMerger.merge(baseWindows(w(9, 0, 18, 0)), times(LocalTime.of(20, 0)));

        assertThat(merged.intervals()).containsExactly(w(9, 0, 18, 0));
        assertThat(merged.times()).containsExactly(LocalTime.of(20, 0));
    }

    @Test
    @DisplayName("should keep both parts when base times meet extra windows")
    void should_keepBothParts_when_baseTimesMeetExtraWindows() {
        AvailableDay merged = ExtraHoursMerger.merge(baseTimes(LocalTime.of(10, 0)), windows(w(18, 0, 19, 0)));

        assertThat(merged.intervals()).containsExactly(w(18, 0, 19, 0));
        assertThat(merged.times()).containsExactly(LocalTime.of(10, 0));
    }

    @Test
    @DisplayName("should return base unchanged when extras are null or empty")
    void should_returnBaseUnchanged_when_extrasAreNullOrEmpty() {
        AvailableDay base = baseWindows(w(9, 0, 18, 0));

        assertThat(ExtraHoursMerger.merge(base, null)).isSameAs(base);
        assertThat(ExtraHoursMerger.merge(base, new ExtraHoursDto(WeekdayMode.INTERVAL, List.of(), List.of())))
                .isSameAs(base);
    }

    @Test
    @DisplayName("should cut the covered part when subtracting base from requested")
    void should_cutTheCoveredPart_when_subtractingBaseFromRequested() {
        List<WorkIntervalDto> rest = ExtraHoursMerger.subtract(List.of(w(9, 0, 19, 30)), List.of(w(9, 0, 18, 0)));

        assertThat(rest).containsExactly(w(18, 0, 19, 30));
    }

    @Test
    @DisplayName("should return nothing when requested is fully inside base")
    void should_returnNothing_when_requestedIsFullyInsideBase() {
        assertThat(ExtraHoursMerger.subtract(List.of(w(10, 0, 12, 0)), List.of(w(9, 0, 18, 0)))).isEmpty();
    }

    @Test
    @DisplayName("should keep both sides when base covers the middle of requested")
    void should_keepBothSides_when_baseCoversTheMiddleOfRequested() {
        List<WorkIntervalDto> rest = ExtraHoursMerger.subtract(List.of(w(8, 0, 20, 0)), List.of(w(9, 0, 18, 0)));

        assertThat(rest).containsExactly(w(8, 0, 9, 0), w(18, 0, 20, 0));
    }

    @Test
    @DisplayName("should drop times the base already offers when subtracting times")
    void should_dropTimesTheBaseAlreadyOffers_when_subtractingTimes() {
        List<LocalTime> rest = ExtraHoursMerger.subtractTimes(
                List.of(LocalTime.of(12, 0), LocalTime.of(15, 0)), List.of(LocalTime.of(10, 0), LocalTime.of(12, 0)));

        assertThat(rest).containsExactly(LocalTime.of(15, 0));
    }

    @Test
    @DisplayName("should merge touching windows when canonicalising")
    void should_mergeTouchingWindows_when_canonicalising() {
        assertThat(ExtraHoursMerger.canonical(List.of(w(11, 30, 12, 0), w(10, 0, 11, 30))))
                .containsExactly(w(10, 0, 12, 0));
    }

    @Test
    @DisplayName("should keep base fields and fill merged view when applying extras to a day off")
    void should_keepBaseFieldsAndFillMergedView_when_applyingExtrasToADayOff() {
        EffectiveDayResponse dayOff = new EffectiveDayResponse(DATE, EffectiveDaySource.OVERRIDE_DAY_OFF, List.of());

        EffectiveDayResponse applied = ExtraHoursMerger.apply(dayOff, windows(w(10, 0, 12, 0)));

        assertThat(applied.source()).isEqualTo(EffectiveDaySource.OVERRIDE_DAY_OFF);
        assertThat(applied.intervals()).isEmpty();
        assertThat(applied.extra()).isEqualTo(windows(w(10, 0, 12, 0)));
        assertThat(applied.availableIntervals()).containsExactly(w(10, 0, 12, 0));
        assertThat(applied.availableWindows()).containsExactly(w(10, 0, 12, 0));
        assertThat(applied.isWorkingDay()).isTrue();
    }

    @Test
    @DisplayName("should derive display window when merged day declares times")
    void should_deriveDisplayWindow_when_mergedDayDeclaresTimes() {
        EffectiveDayResponse noSchedule = new EffectiveDayResponse(DATE, EffectiveDaySource.NO_SCHEDULE, List.of());

        EffectiveDayResponse applied = ExtraHoursMerger.apply(
                noSchedule, times(LocalTime.of(10, 0), LocalTime.of(14, 0)));

        assertThat(applied.availableTimes()).containsExactly(LocalTime.of(10, 0), LocalTime.of(14, 0));
        assertThat(applied.availableIntervals()).containsExactly(w(10, 0, 14, 0));
        assertThat(applied.availableWindows()).isEmpty();
    }

    @Test
    @DisplayName("should return same day when no extras")
    void should_returnSameDay_when_noExtras() {
        EffectiveDayResponse template = new EffectiveDayResponse(
                DATE, EffectiveDaySource.TEMPLATE, List.of(w(9, 0, 18, 0)));

        assertThat(ExtraHoursMerger.apply(template, null)).isSameAs(template);
        assertThat(template.extra()).isNull();
        assertThat(template.availableIntervals()).isEqualTo(template.intervals());
        assertThat(template.availableWindows()).isEqualTo(template.intervals());
    }

    @Test
    @DisplayName("should treat explicit day as times only when derive base parts")
    void should_treatExplicitDayAsTimesOnly_when_deriveBaseParts() {
        EffectiveDayResponse explicit = new EffectiveDayResponse(DATE, EffectiveDaySource.TEMPLATE,
                List.of(w(10, 0, 14, 0)), List.of(LocalTime.of(10, 0), LocalTime.of(14, 0)));

        AvailableDay base = ExtraHoursMerger.baseOf(explicit);

        assertThat(base.intervals()).as("the derived [min..max] window is display-only, never a grid window").isEmpty();
        assertThat(base.times()).containsExactly(LocalTime.of(10, 0), LocalTime.of(14, 0));
        assertThat(explicit.availableWindows()).isEmpty();
    }
}
