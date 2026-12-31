package com.beautica.booking.service;

import com.beautica.common.BookingWindow;
import com.beautica.common.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit pin for {@link BookingStartsAtValidator}'s <b>actor-dispatching overload</b>
 * {@code validate(startsAt, clock, initiatedByProvider)} — the reschedule-parity fix.
 *
 * <h2>What was untested before</h2>
 * The two floors themselves ({@code validate} = 15 min, {@code validateStaff} = 0 min) had coverage
 * through their call sites; the DISPATCH between them had none. Every existing sub-15-minute
 * reschedule test is CLIENT-initiated ({@code BookingRescheduleGuardChainIT:121},
 * {@code AppointmentRescheduleIT:254}), and every provider-initiated reschedule test targets a
 * {@code plusDays(2)}-class time far above BOTH floors — so reverting the dispatch to the strict
 * client floor left the whole suite green.
 *
 * <h2>Why a plain Mockito-free unit test</h2>
 * The class is a package-private static utility whose only collaborator is a {@link Clock}. A fixed
 * clock makes every boundary ("exactly now", "exactly the 15-minute cutoff", "one second past the
 * horizon") deterministic — none of which is expressible over the HTTP stack, whose clock is live.
 */
@DisplayName("BookingStartsAtValidator — actor-dispatching floor (reschedule parity)")
class BookingStartsAtValidatorTest {

    private static final Instant NOW = Instant.parse("2026-07-25T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private static final boolean PROVIDER = true;
    private static final boolean CLIENT = false;
    private static final int HORIZON = BookingWindow.DEFAULT_MAX_DAYS_AHEAD;

    /** Inside the 15-minute CLIENT floor, comfortably outside the 0-minute STAFF floor. */
    private static OffsetDateTime inFiveMinutes() {
        return at(NOW.plusSeconds(5 * 60));
    }

    private static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    // ── the relaxed (provider) arm ───────────────────────────────────────────────

    @Nested
    @DisplayName("initiatedByProvider = true — the STAFF floor (minimum lead 0)")
    class ProviderFloor {

        @Test
        @DisplayName("accepts a start 5 minutes out — the very start the CLIENT floor rejects "
                + "(the whole point of the dispatch)")
        void should_acceptFiveMinutesFromNow_when_initiatedByProvider() {
            assertThatCode(() -> BookingStartsAtValidator.validate(inFiveMinutes(), CLOCK, PROVIDER, HORIZON))
                    .as("a master moving a booking to 'in 5 minutes' is a start the same master "
                            + "could have CREATED through the walk-in path — it must not 400")
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("accepts a start of exactly now — the 0-minute floor's inclusive boundary")
        void should_acceptExactlyNow_when_initiatedByProvider() {
            assertThatCode(() -> BookingStartsAtValidator.validate(at(NOW), CLOCK, PROVIDER, HORIZON))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("rejects a start one second in the past with 400 \"Booking cannot start in the "
                + "past\" — the relaxed floor is ZERO, not unbounded")
        void should_rejectPastStart_when_initiatedByProvider() {
            OffsetDateTime aSecondAgo = at(NOW.minusSeconds(1));

            assertThatThrownBy(() -> BookingStartsAtValidator.validate(aSecondAgo, CLOCK, PROVIDER, HORIZON))
                    .as("removing the floor entirely (rather than relaxing it to 0) would let a "
                            + "provider back-date a booking into a state that is born needing closure")
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("Booking cannot start in the past")
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }

        @Test
        @DisplayName("still enforces the horizon horizon — the relaxed floor moves the LOWER "
                + "bound only")
        void should_rejectBeyondHorizon_when_initiatedByProvider() {
            OffsetDateTime pastHorizon = at(NOW.plusSeconds((HORIZON + 1) * 86_400L));

            assertThatThrownBy(() -> BookingStartsAtValidator.validate(pastHorizon, CLOCK, PROVIDER, HORIZON))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("Booking cannot be more than " + HORIZON
                            + " days in the future")
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    // ── the untouched (client) arm ───────────────────────────────────────────────

    @Nested
    @DisplayName("initiatedByProvider = false — the CLIENT floor (15 min), untouched")
    class ClientFloor {

        @Test
        @DisplayName("rejects a start 5 minutes out with 409 and the 15-minute log message — non-vacuity "
                + "for the provider arm above, and the guard against a blanket relaxation")
        void should_rejectFiveMinutesFromNow_when_initiatedByClient() {
            assertThatThrownBy(() -> BookingStartsAtValidator.validate(inFiveMinutes(), CLOCK, CLIENT, HORIZON))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("Booking must start at least " + BookingWindow.MIN_MINUTES_AHEAD
                            + " minutes from now")
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(HttpStatus.CONFLICT);
        }

        @Test
        @DisplayName("accepts a start exactly at the 15-minute cutoff (inclusive boundary)")
        void should_acceptExactlyAtCutoff_when_initiatedByClient() {
            OffsetDateTime atCutoff = at(NOW.plusSeconds(BookingWindow.MIN_MINUTES_AHEAD * 60L));

            assertThatCode(() -> BookingStartsAtValidator.validate(atCutoff, CLOCK, CLIENT, HORIZON))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("rejects a start one second below the 15-minute cutoff (exclusive on the other "
                + "side — the off-by-one pin)")
        void should_rejectOneSecondBelowCutoff_when_initiatedByClient() {
            OffsetDateTime justBelow = at(NOW.plusSeconds(BookingWindow.MIN_MINUTES_AHEAD * 60L - 1));

            assertThatThrownBy(() -> BookingStartsAtValidator.validate(justBelow, CLOCK, CLIENT, HORIZON))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining(String.valueOf(BookingWindow.MIN_MINUTES_AHEAD))
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(HttpStatus.CONFLICT);
        }

        @Test
        @DisplayName("rejects a start one second in the past with the same 409 as a start that is too close")
        void should_rejectPastStartWithConflict_when_initiatedByClient() {
            OffsetDateTime aSecondAgo = at(NOW.minusSeconds(1));

            assertThatThrownBy(() -> BookingStartsAtValidator.validate(aSecondAgo, CLOCK, CLIENT, HORIZON))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(HttpStatus.CONFLICT);
        }
    }

    // ── the horizon across a Kyiv DST transition (nightly time bomb, 2026-10-27) ─────

    /**
     * The horizon is ELAPSED time ({@code Duration.between(now, startsAt).toDays()}), not Kyiv civil
     * days. {@code BookingServiceTest} once built its "181 days ahead" fixtures with
     * {@code ZonedDateTime.now(clock).plusDays(181)} over an {@code Instant.now()}-based clock: from
     * 2026-10-25 (after the fall-back) that span crosses only the 2027-03-28 spring-forward, is
     * 180 d 23 h long, and slipped under the horizon — the nightly went red with no code change.
     * These pins fix the clock in that window so the trap is reproduced deterministically and any
     * future fixture written in civil days is told why it is wrong.
     */
    @Nested
    @DisplayName("HORIZON horizon across a Kyiv DST transition — elapsed time, not civil days")
    class HorizonAcrossDst {

        private static final ZoneId KYIV = ZoneId.of("Europe/Kyiv");
        /** After the 2026-10-25 fall-back: +181 civil days crosses ONLY the 2027-03-28 spring-forward. */
        private static final Clock KYIV_WINTER_CLOCK =
                Clock.fixed(Instant.parse("2026-10-27T10:00:00Z"), KYIV);

        @Test
        @DisplayName("rejects exactly HORIZON + 1 days of elapsed time with 400")
        void should_rejectElapsedDaysBeyondHorizon_when_spanCrossesSpringForward() {
            OffsetDateTime beyond = OffsetDateTime.ofInstant(KYIV_WINTER_CLOCK.instant()
                    .plus(Duration.ofDays(HORIZON + 1L)), KYIV);

            assertThatThrownBy(() -> BookingStartsAtValidator.validate(beyond, KYIV_WINTER_CLOCK, CLIENT, HORIZON))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }

        @Test
        @DisplayName("accepts exactly HORIZON days of elapsed time (inclusive upper bound)")
        void should_acceptElapsedDaysAtHorizon_when_spanCrossesSpringForward() {
            OffsetDateTime atHorizon = OffsetDateTime.ofInstant(KYIV_WINTER_CLOCK.instant()
                    .plus(Duration.ofDays(HORIZON)), KYIV);

            assertThatCode(() -> BookingStartsAtValidator.validate(atHorizon, KYIV_WINTER_CLOCK, CLIENT, HORIZON))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("fixture trap: HORIZON + 1 Kyiv CIVIL days is one hour short of that many "
                + "elapsed days here — never build a horizon fixture with ZonedDateTime.plusDays")
        void should_beOneHourShort_when_civilDaysCrossSpringForward() {
            ZonedDateTime now = ZonedDateTime.now(KYIV_WINTER_CLOCK);

            Duration civilSpan = Duration.between(now, now.plusDays(HORIZON + 1L));

            assertThat(civilSpan)
                    .as("181 civil days across one spring-forward = 181 d − 1 h; toDays() truncates "
                            + "that to 180, which the horizon guard ACCEPTS")
                    .isEqualTo(Duration.ofDays(HORIZON + 1L).minusHours(1));
        }
    }

    @Nested
    @DisplayName("the 2-year horizon (730 days, 2026-12-06) — one client path, one staff path")
    class TwoYearHorizon {

        @Test
        @DisplayName("CLIENT path: a start 729 days out is accepted, 731 days out is rejected with 400")
        void should_acceptDay729AndRejectDay731_when_clientPath() {
            OffsetDateTime day729 = at(NOW.plus(Duration.ofDays(729)));
            OffsetDateTime day731 = at(NOW.plus(Duration.ofDays(731)));

            assertThatCode(() -> BookingStartsAtValidator.validate(day729, CLOCK, HORIZON))
                    .doesNotThrowAnyException();
            assertThatThrownBy(() -> BookingStartsAtValidator.validate(day731, CLOCK, HORIZON))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("Booking cannot be more than 730 days in the future")
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }

        @Test
        @DisplayName("STAFF path: a start 729 days out is accepted, 731 days out is rejected with 400")
        void should_acceptDay729AndRejectDay731_when_staffPath() {
            OffsetDateTime day729 = at(NOW.plus(Duration.ofDays(729)));
            OffsetDateTime day731 = at(NOW.plus(Duration.ofDays(731)));

            assertThatCode(() -> BookingStartsAtValidator.validateStaff(day729, CLOCK, HORIZON))
                    .doesNotThrowAnyException();
            assertThatThrownBy(() -> BookingStartsAtValidator.validateStaff(day731, CLOCK, HORIZON))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("Booking cannot be more than 730 days in the future");
        }

        @Test
        @DisplayName("a lowered configured horizon is honoured: with 30 days, day 31 is rejected")
        void should_rejectBeyondConfiguredHorizon_when_propertyLowered() {
            OffsetDateTime day31 = at(NOW.plus(Duration.ofDays(31)));

            assertThatThrownBy(() -> BookingStartsAtValidator.validate(day31, CLOCK, 30))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("Booking cannot be more than 30 days in the future");
        }
    }

    // ── the dispatch itself ──────────────────────────────────────────────────────

    @Test
    @DisplayName("the two arms genuinely disagree on the SAME instant — the flag, not the instant, "
            + "decides the verdict")
    void should_produceOppositeVerdictsForTheSameInstant_when_onlyTheActorFlagDiffers() {
        OffsetDateTime sameInstant = inFiveMinutes();

        assertThatCode(() -> BookingStartsAtValidator.validate(sameInstant, CLOCK, PROVIDER, HORIZON))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> BookingStartsAtValidator.validate(sameInstant, CLOCK, CLIENT, HORIZON))
                .isInstanceOf(BusinessException.class);

        assertThat(BookingWindow.MIN_MINUTES_AHEAD)
                .as("fixture sanity: 5 minutes must genuinely sit below the client floor, or the "
                        + "assertions above prove nothing")
                .isGreaterThan(5);
    }
}
