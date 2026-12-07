package com.beautica.master.timeblock;

import com.beautica.common.TimeZones;
import com.beautica.common.util.TimeSlotCalculator.TimeRange;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class TimeBlockDayClipperTest {

    private static final ZoneId KYIV = TimeZones.KYIV;
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 7);

    private static TimeRange range(LocalDateTime start, LocalDateTime end) {
        return new TimeRange(start.atZone(KYIV).toInstant(), end.atZone(KYIV).toInstant());
    }

    @Test
    void should_returnWholeBlock_when_blockInsideOneDay() {
        TimeRange block = range(MONDAY.atTime(14, 0), MONDAY.atTime(15, 0));

        Optional<TimeRange> clipped = TimeBlockDayClipper.clip(block, MONDAY, KYIV);

        assertThat(clipped).contains(block);
    }

    @Test
    void should_clipToEachCoveredDay_when_blockSpansSeveralDays() {
        TimeRange block = range(MONDAY.atTime(10, 0), MONDAY.plusDays(2).atTime(18, 0));

        Optional<TimeRange> first = TimeBlockDayClipper.clip(block, MONDAY, KYIV);
        Optional<TimeRange> middle = TimeBlockDayClipper.clip(block, MONDAY.plusDays(1), KYIV);
        Optional<TimeRange> last = TimeBlockDayClipper.clip(block, MONDAY.plusDays(2), KYIV);

        assertThat(first).contains(range(MONDAY.atTime(10, 0), MONDAY.plusDays(1).atStartOfDay()));
        assertThat(middle).contains(range(MONDAY.plusDays(1).atStartOfDay(), MONDAY.plusDays(2).atStartOfDay()));
        assertThat(last).contains(range(MONDAY.plusDays(2).atStartOfDay(), MONDAY.plusDays(2).atTime(18, 0)));
    }

    @Test
    void should_returnEmpty_when_blockEndsExactlyAtMidnightOfTheNextDay() {
        TimeRange block = range(MONDAY.atTime(22, 0), MONDAY.plusDays(1).atStartOfDay());

        Optional<TimeRange> nextDay = TimeBlockDayClipper.clip(block, MONDAY.plusDays(1), KYIV);

        assertThat(nextDay).isEmpty();
    }

    @Test
    void should_returnEmpty_when_blockIsOnAnotherDay() {
        TimeRange block = range(MONDAY.atTime(10, 0), MONDAY.atTime(11, 0));

        assertThat(TimeBlockDayClipper.clip(block, MONDAY.minusDays(1), KYIV)).isEmpty();
        assertThat(TimeBlockDayClipper.clip(block, MONDAY.plusDays(1), KYIV)).isEmpty();
    }

    @Test
    void should_use23HourDay_when_clippingOnSpringForwardDay() {
        // Europe/Kyiv springs forward on the last Sunday of March (2027-03-28, 03:00 -> 04:00).
        LocalDate springDay = LocalDate.of(2027, 3, 28);
        TimeRange block = range(springDay.minusDays(1).atTime(12, 0), springDay.plusDays(1).atTime(12, 0));

        TimeRange clipped = TimeBlockDayClipper.clip(block, springDay, KYIV).orElseThrow();

        assertThat(Duration.between(clipped.start(), clipped.end())).isEqualTo(Duration.ofHours(23));
        assertThat(clipped.start()).isEqualTo(springDay.atStartOfDay(KYIV).toInstant());
    }

    @Test
    void should_use25HourDay_when_clippingOnFallBackDay() {
        // Europe/Kyiv falls back on the last Sunday of October (2026-10-25, 04:00 -> 03:00).
        LocalDate fallDay = LocalDate.of(2026, 10, 25);
        TimeRange block = range(fallDay.minusDays(1).atTime(12, 0), fallDay.plusDays(1).atTime(12, 0));

        TimeRange clipped = TimeBlockDayClipper.clip(block, fallDay, KYIV).orElseThrow();

        assertThat(Duration.between(clipped.start(), clipped.end())).isEqualTo(Duration.ofHours(25));
    }
}
