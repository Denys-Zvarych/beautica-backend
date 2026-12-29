package com.beautica.support;

import com.beautica.common.TimeZones;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("MutableTestClock — zoned views share one movable instant")
class MutableTestClockTest {

    /** Kyiv 2027-03-08 00:00:01 (UTC+2), still 2027-03-07 in UTC. */
    private static final Instant JUST_AFTER_KYIV_MIDNIGHT = Instant.parse("2027-03-07T22:00:01Z");

    @Test
    @DisplayName("a Kyiv view gives the Kyiv date while UTC is still on the day before")
    void should_giveKyivDate_when_utcIsStillYesterday() {
        MutableTestClock clock = new MutableTestClock(JUST_AFTER_KYIV_MIDNIGHT);

        Clock kyiv = clock.withZone(TimeZones.KYIV);

        assertThat(kyiv.getZone()).isEqualTo(TimeZones.KYIV);
        assertThat(LocalDate.now(kyiv)).isEqualTo(LocalDate.of(2027, 3, 8));
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
        assertThat(LocalDate.now(clock)).isEqualTo(LocalDate.of(2027, 3, 7));
    }

    @Test
    @DisplayName("advancing or setting the original moves a view taken earlier")
    void should_moveExistingView_when_originalMoves() {
        MutableTestClock clock = new MutableTestClock(JUST_AFTER_KYIV_MIDNIGHT);
        Clock kyiv = clock.withZone(TimeZones.KYIV);

        clock.advance(Duration.ofDays(1));

        assertThat(kyiv.instant()).isEqualTo(JUST_AFTER_KYIV_MIDNIGHT.plus(Duration.ofDays(1)));
        assertThat(LocalDate.now(kyiv)).isEqualTo(LocalDate.of(2027, 3, 9));

        clock.set(JUST_AFTER_KYIV_MIDNIGHT);

        assertThat(kyiv.instant()).isEqualTo(JUST_AFTER_KYIV_MIDNIGHT);
    }
}
