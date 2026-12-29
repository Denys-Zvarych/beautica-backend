package com.beautica.search;

import com.beautica.booking.service.ScheduleOverrideConflictService;
import com.beautica.common.DateRange;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.search.service.StrictBookableResolver.StrictBookableSet;
import com.beautica.support.BookableMasterSeeder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Free in a period — the verdict equals the slot list (phase 766, real Postgres, fixed clock)")
class FreeInPeriodIT extends AbstractFreeInPeriodIT {

    /** One week after the fixed today. */
    private static final LocalDate D = LocalDate.of(2027, 3, 8);

    private void assertVerdict(Pro pro, DateRange period, boolean free) {
        clearCaches();
        assertThat(slotListHasTime(pro, period)).as("slot list, %s", period).isEqualTo(free);
        assertThat(resolve(period, pro).assignmentIds().contains(pro.assignmentId()))
                .as("period verdict, %s", period).isEqualTo(free);
    }

    /** Compares every (provider service, period) pair; returns the verdicts seen so callers can require both kinds. */
    private List<Boolean> assertAgreement(List<Pro> services, List<DateRange> periods) {
        List<Boolean> seen = new ArrayList<>();
        for (DateRange period : periods) {
            clearCaches();
            StrictBookableSet set = resolve(period, services.toArray(Pro[]::new));
            for (int i = 0; i < services.size(); i++) {
                Pro service = services.get(i);
                boolean reference = slotListHasTime(service, period);
                assertThat(set.assignmentIds().contains(service.assignmentId()))
                        .as("fixture #%d, period %s: verdict against the slot list", i, period)
                        .isEqualTo(reference);
                boolean anyOfMaster = services.stream()
                        .filter(s -> s.masterId().equals(service.masterId()))
                        .anyMatch(s -> slotListHasTime(s, period));
                assertThat(set.masterIds().contains(service.masterId()))
                        .as("fixture #%d, period %s: master membership", i, period).isEqualTo(anyOfMaster);
                seen.add(reference);
            }
        }
        return seen;
    }

    @Test
    @DisplayName("for every master and service the verdict is true exactly when the slot list has a time")
    void should_agreeWithSlotList_when_checkedDayByDay() {
        Pro alwaysOpen = pro();
        BookableMasterSeeder.seedUsableSchedule(jdbcTemplate, alwaysOpen.masterId(), today());

        Pro fullyBooked = pro();
        hours(fullyBooked, D, window("09:00", "10:00"));
        book(fullyBooked, kyiv(D, 9, 0));

        Pro shortFits = pro();
        Pro longDoesNot = anotherService(shortFits, 120);
        hours(shortFits, D.plusDays(1), window("09:00", "11:00"));
        book(shortFits, kyiv(D.plusDays(1), 9, 0));

        Pro twoBookings = pro();
        hours(twoBookings, D.plusDays(2), window("09:00", "17:00"));
        book(twoBookings, kyiv(D.plusDays(2), 9, 0));
        book(twoBookings, kyiv(D.plusDays(2), 16, 0));

        Pro dayOffOnly = pro();
        dayOff(dayOffOnly, D.plusDays(1));

        Pro explicit = pro();
        declared(explicit, D.plusDays(3), "10:00", "14:00");
        book(explicit, kyiv(D.plusDays(3), 10, 0));

        Pro noSchedule = pro();

        Pro tooLong = pro();
        duration(tooLong, 90, 0);
        hours(tooLong, D, window("09:00", "10:00"));

        List<DateRange> periods = new ArrayList<>();
        for (int i = 0; i <= 4; i++) {
            periods.add(day(D.plusDays(i)));
        }
        periods.add(period(D, D.plusDays(3)));
        periods.add(period(D.plusDays(4), D.plusDays(6)));
        periods.add(period(today(), today().plusDays(30)));

        List<Boolean> seen = assertAgreement(List.of(alwaysOpen, fullyBooked, shortFits, longDoesNot, twoBookings,
                dayOffOnly, explicit, noSchedule, tooLong), periods);

        assertThat(seen).as("the fixture must hold free and not-free pairs").contains(true, false);
    }

    @Test
    @DisplayName("free only on the first day of the period: found")
    void should_find_when_freeOnlyOnFirstDay() {
        Pro pro = pro();
        hours(pro, D, window("09:00", "10:00"));

        assertVerdict(pro, period(D, D.plusDays(5)), true);
    }

    @Test
    @DisplayName("free only on the last day of the period: found")
    void should_find_when_freeOnlyOnLastDay() {
        Pro pro = pro();
        hours(pro, D.plusDays(5), window("09:00", "10:00"));

        assertVerdict(pro, period(D, D.plusDays(5)), true);
    }

    @Test
    @DisplayName("free only the day before and the day after the period: not found")
    void should_notFind_when_freeOnlyOutside() {
        Pro pro = pro();
        hours(pro, D.minusDays(1), window("09:00", "10:00"));
        hours(pro, D.plusDays(6), window("09:00", "10:00"));

        assertVerdict(pro, period(D, D.plusDays(5)), false);
        assertVerdict(pro, period(D.minusDays(1), D.minusDays(1)), true);
    }

    @Test
    @DisplayName("the only start is bookable exactly 15 minutes ahead and not 14 minutes ahead")
    void should_includeAtExactly15Minutes_and_excludeOneMinuteLess() {
        Pro pro = pro();
        hours(pro, D, window("10:00", "11:00"));

        clock.set(kyiv(D, 9, 45).toInstant());
        assertVerdict(pro, day(D), true);

        clock.set(kyiv(D, 9, 46).toInstant());
        assertVerdict(pro, day(D), false);
    }

    @Test
    @DisplayName("at Kyiv 00:00:01 'today' is the Kyiv day: today + 730 is accepted and yesterday is never free")
    void should_useKyivDay_when_utcIsStillYesterday() {
        LocalDate kyivDay = D.plusDays(2);
        Pro yesterdayOnly = pro();
        hours(yesterdayOnly, kyivDay.minusDays(1), window("23:00", "23:59"));
        Pro todayOnly = pro();
        hours(todayOnly, kyivDay, window("00:30", "01:30"));
        Pro horizonOnly = pro();
        hours(horizonOnly, kyivDay.plusDays(730), window("09:00", "10:00"));

        clock.set(kyiv(kyivDay, 0, 0).plusSeconds(1).toInstant());
        assertThat(LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)).isEqualTo(kyivDay.minusDays(1));

        assertVerdict(yesterdayOnly, period(kyivDay.minusDays(1), kyivDay), false);
        assertVerdict(todayOnly, day(kyivDay), true);
        assertVerdict(horizonOnly, day(kyivDay.plusDays(730)), true);
    }

    @Test
    @DisplayName("free only on the last day of the booking horizon (today + 730): found")
    void should_find_when_freeOnlyOnLastDayOfHorizon() {
        Pro pro = pro();
        LocalDate last = today().plusDays(730);
        hours(pro, last, window("09:00", "10:00"));

        assertVerdict(pro, period(last.minusDays(30), last), true);
        assertVerdict(pro, period(last.minusDays(31), last.minusDays(1)), false);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"2027-03-28", "2027-10-31"})
    @DisplayName("around the skipped and the repeated hour the verdict equals the slot list")
    void should_agreeWithSlotList_when_clockChanges(String change) {
        LocalDate date = LocalDate.parse(change);
        List<Pro> services = new ArrayList<>();
        for (String[] bounds : new String[][] {
                {"02:00", "03:00"}, {"03:00", "04:00"}, {"02:00", "05:00"},
                {"03:00", "05:00"}, {"02:30", "04:30"}, {"03:00", "03:30"}}) {
            Pro sixty = pro();
            hours(sixty, date, window(bounds[0], bounds[1]));
            services.add(sixty);
            services.add(anotherService(sixty, 120));
            services.add(anotherService(sixty, 180));
        }
        for (String time : new String[] {"03:00", "03:30", "04:00"}) {
            Pro pro = pro();
            declared(pro, date, time);
            services.add(pro);
        }

        List<Boolean> seen = assertAgreement(services, List.of(day(date), period(date.minusDays(1), date.plusDays(1))));

        assertThat(seen).as("the fixture must hold free and not-free pairs").contains(true, false);
    }

    // ── occupancy ───────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("the buffer after a service must fit inside the window too")
    void should_countBuffer_when_serviceHasOne() {
        Pro noRoom = pro();
        duration(noRoom, 60, 15);
        hours(noRoom, D, window("09:00", "10:00"));
        Pro room = pro();
        duration(room, 60, 15);
        hours(room, D, window("09:00", "10:15"));

        assertVerdict(noRoom, day(D), false);
        assertVerdict(room, day(D), true);
    }

    @Test
    @DisplayName("a duration that fits exactly is found; one minute more is not")
    void should_find_onlyWhenDurationFits() {
        Pro exact = pro();
        hours(exact, D, window("09:00", "10:00"));
        Pro over = anotherService(exact, 61);

        assertVerdict(exact, day(D), true);
        assertVerdict(over, day(D), false);
    }

    @Test
    @DisplayName("a break in the middle of the day is not bridged")
    void should_notBridgeBreak_when_dayHasTwoWindows() {
        Pro sixty = pro();
        hours(sixty, D, window("09:00", "10:00"), window("11:00", "12:00"));
        Pro ninety = anotherService(sixty, 90);

        assertVerdict(sixty, day(D), true);
        assertVerdict(ninety, day(D), false);
    }

    @Test
    @DisplayName("a day of explicit times is free while one declared time is free")
    void should_followExplicitTimes_when_dayDeclaresThem() {
        Pro pro = pro();
        declared(pro, D, "10:00", "14:00");
        book(pro, kyiv(D, 10, 0));
        assertVerdict(pro, day(D), true);

        book(pro, kyiv(D, 14, 0));
        assertVerdict(pro, day(D), false);
    }

    @Test
    @DisplayName("extra hours make a day free until they are booked")
    void should_find_when_onlyExtraHours() {
        Pro pro = pro();
        assertVerdict(pro, day(D), false);

        scheduleService.addExtraHoursUnderLock(pro.userId(), pro.masterId(), D,
                new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(window("18:00", "19:00")), null));
        assertVerdict(pro, day(D), true);

        book(pro, kyiv(D, 18, 0));
        assertVerdict(pro, day(D), false);
    }

    @Test
    @DisplayName("a note of several days that began before the period takes the time inside it")
    void should_countNote_when_itBeganBeforeThePeriod() {
        Pro covered = pro();
        hours(covered, D, window("09:00", "17:00"));
        hours(covered, D.plusDays(1), window("09:00", "17:00"));
        note(covered, kyiv(D.minusDays(3), 12, 0), kyiv(D.plusDays(1), 18, 0));
        Pro partly = pro();
        hours(partly, D, window("09:00", "17:00"));
        note(partly, kyiv(D.minusDays(3), 12, 0), kyiv(D, 16, 0));

        assertVerdict(covered, period(D, D.plusDays(1)), false);
        assertVerdict(partly, day(D), true);
        assertVerdict(anotherService(partly, 90), day(D), false);
    }
}
