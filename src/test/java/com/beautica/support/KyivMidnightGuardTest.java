package com.beautica.support;

import com.beautica.common.TimeZones;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class KyivMidnightGuardTest {

    private static Instant kyiv(String localDateTime) {
        return LocalDateTime.parse(localDateTime).atZone(TimeZones.KYIV).toInstant();
    }

    @ParameterizedTest
    @ValueSource(strings = {"2027-06-15T12:00:00", "2027-06-15T00:00:00", "2027-06-15T00:01:00", "2027-06-15T23:58:59"})
    void should_notWait_when_dayEndIsFurtherThanTheWindow(String now) {
        Duration wait = KyivMidnightGuard.waitBeforeStart(kyiv(now));

        assertThat(wait).isEqualTo(Duration.ZERO);
    }

    @Test
    void should_waitIntoNextKyivDate_when_insideTheWindow() {
        Instant now = kyiv("2027-06-15T23:59:30");

        Duration wait = KyivMidnightGuard.waitBeforeStart(now);

        assertThat(wait).isEqualTo(Duration.ofSeconds(31));
        assertThat(now.plus(wait).atZone(TimeZones.KYIV).toLocalDate()).isEqualTo(LocalDate.of(2027, 6, 16));
    }

    @Test
    void should_wait_when_exactlyAtTheWindowEdge() {
        Duration wait = KyivMidnightGuard.waitBeforeStart(kyiv("2027-06-15T23:59:00"));

        assertThat(wait).isEqualTo(KyivMidnightGuard.WINDOW.plus(KyivMidnightGuard.PAST_MIDNIGHT));
    }

    /** 2027-03-28 is 23 h long, 2027-10-31 is 25 h long. */
    @ParameterizedTest
    @ValueSource(strings = {"2027-03-28", "2027-10-31"})
    void should_useTheRealEndOfDay_when_dstChanges(String day) {
        Duration beforeEnd = KyivMidnightGuard.waitBeforeStart(kyiv(day + "T23:59:30"));
        Duration hourEarlier = KyivMidnightGuard.waitBeforeStart(kyiv(day + "T22:59:30"));

        assertThat(beforeEnd).isEqualTo(Duration.ofSeconds(31));
        assertThat(hourEarlier).isEqualTo(Duration.ZERO);
    }
}
