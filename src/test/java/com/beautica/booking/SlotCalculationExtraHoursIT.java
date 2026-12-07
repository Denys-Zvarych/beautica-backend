package com.beautica.booking;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.dto.AvailableSlotResponse;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.booking.service.SlotCalculationService;
import com.beautica.common.TimeZones;
import com.beautica.common.cache.MasterCachePrefixEvictor;
import com.beautica.common.util.TimeSlotCalculator;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.MasterWorkingDayResponse;
import com.beautica.master.dto.ScheduleOverrideRequest;
import com.beautica.master.dto.WeeklyScheduleDayRequest;
import com.beautica.master.dto.WeeklyScheduleRequest;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.ScheduleExceptionKind;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.master.service.MasterScheduleService;
import com.beautica.master.service.ScheduleDateMath;
import com.beautica.master.service.ScheduleExtraHoursService;
import com.beautica.service.repository.MasterServiceRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B562 — extra hours merged into the effective schedule, slots and working-days, through the REAL resolver, real
 * slot calculators and real Postgres (service-level, like {@code SlotCalculationScheduleIT}). Pins the merge
 * table's observable consequences: extras alone open a date (also for the client calendar), a touching extra
 * window extends the base grid, a disjoint one restarts the grid at its own start, an extra window covering a
 * base break opens it, a later template re-merges with an existing extras row, a narrowing override keeps the
 * extras, a mixed day offers both parts' starts, and the DST gap yields no start.
 */
@DisplayName("SlotCalculationExtraHoursIT — base ∪ extra hours through resolver, slots and working-days (real Postgres)")
@Import(SlotCalculationExtraHoursIT.FrozenKyivClockConfig.class)
class SlotCalculationExtraHoursIT extends AbstractIntegrationTest {

    private static final BigDecimal PRICE = new BigDecimal("100.00");
    /** A Monday (ISO 1) well after the frozen "today" (2024-01-01), outside DST transitions. */
    private static final LocalDate MONDAY = LocalDate.of(2024, 6, 3);

    @TestConfiguration
    static class FrozenKyivClockConfig {
        @Bean
        Clock systemClock() {
            return Clock.fixed(Instant.parse("2024-01-01T10:00:00Z"), TimeZones.KYIV);
        }
    }

    @Autowired
    private MasterScheduleService masterScheduleService;

    @Autowired
    private ScheduleExtraHoursService extraHoursService;

    @Autowired
    private TimeSlotCalculator timeSlotCalculator;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private MasterServiceRepository masterServiceRepository;

    @Autowired
    private com.beautica.master.timeblock.repository.MasterTimeBlockRepository timeBlockRepository;

    @Autowired
    private org.springframework.cache.CacheManager slotCacheManager;

    @Autowired
    private JdbcTemplate jdbc;

    private record Seed(UUID masterId, UUID actorId, UUID masterServiceId) {
    }

    private Seed seedMasterWithService(int durationMinutes) {
        UUID userId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, role, first_name, last_name, "
                        + "is_active, email_verified) VALUES (?, ?, 'x', 'INDEPENDENT_MASTER', "
                        + "'Ind', 'Master', true, true)",
                userId, "ind-" + userId + "@beautica.test");
        UUID masterId = UUID.randomUUID();
        jdbc.update("INSERT INTO masters (id, user_id, master_type, review_count, is_active, "
                        + "created_at, updated_at) VALUES (?, ?, 'INDEPENDENT_MASTER', 0, true, NOW(), NOW())",
                masterId, userId);
        UUID serviceDefId = UUID.randomUUID();
        jdbc.update("INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, "
                        + "base_duration_minutes, base_price, buffer_minutes_after, is_active, "
                        + "created_at, updated_at) VALUES (?, 'INDEPENDENT_MASTER', ?, 'Svc', ?, ?, ?, 0, "
                        + "true, NOW(), NOW())",
                serviceDefId, userId, resolveServiceTypeId(), durationMinutes, PRICE);
        UUID masterServiceId = UUID.randomUUID();
        jdbc.update("INSERT INTO master_services (id, master_id, service_def_id, is_active, "
                        + "created_at, updated_at) VALUES (?, ?, ?, true, NOW(), NOW())",
                masterServiceId, masterId, serviceDefId);
        return new Seed(masterId, userId, masterServiceId);
    }

    private UUID resolveServiceTypeId() {
        return jdbc.queryForObject(
                "SELECT st.id FROM service_types st "
                        + "JOIN platform_categories pc ON pc.name = st.platform_category_name "
                        + "WHERE st.is_active = TRUE AND pc.active = TRUE AND pc.status = 'APPROVED' "
                        + "ORDER BY st.name_uk LIMIT 1",
                UUID.class);
    }

    /** A slot service whose "now" is a week before {@code date}, so no lead-time filter trims a slot. */
    private SlotCalculationService slotServiceWithTodayBefore(LocalDate date) {
        Instant now = date.minusDays(7).atStartOfDay(TimeZones.KYIV).toInstant();
        Clock fixed = Clock.fixed(now, ZoneOffset.UTC);
        return new SlotCalculationService(
                bookingRepository, masterServiceRepository, masterScheduleService,
                new ScheduleDateMath(fixed), timeSlotCalculator,
                new MasterCachePrefixEvictor(slotCacheManager), fixed,
                new com.beautica.config.BookingSmsProperties(), timeBlockRepository);
    }

    private static WorkIntervalDto iv(int fromH, int fromM, int toH, int toM) {
        return new WorkIntervalDto(LocalTime.of(fromH, fromM), LocalTime.of(toH, toM));
    }

    private static WeeklyScheduleRequest weekly(LocalDate from, LocalDate to, WeeklyScheduleDayRequest... days) {
        return new WeeklyScheduleRequest(from, to, List.of(days));
    }

    private static WeeklyScheduleDayRequest dayOfWeek(int dow, WorkIntervalDto... intervals) {
        return new WeeklyScheduleDayRequest(dow, List.of(intervals));
    }

    private void template(Seed s, LocalDate date, WorkIntervalDto... intervals) {
        masterScheduleService.upsertWeeklySchedule(s.actorId(), s.masterId(), null,
                weekly(date, null, dayOfWeek(date.getDayOfWeek().getValue(), intervals)));
    }

    private void addWindows(Seed s, LocalDate date, WorkIntervalDto... windows) {
        extraHoursService.addExtraHours(s.actorId(), s.masterId(), date,
                new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(windows), null));
    }

    private List<LocalTime> slotStarts(Seed s, LocalDate date) {
        List<AvailableSlotResponse> slots = slotServiceWithTodayBefore(date)
                .getAvailableSlots(s.masterId(), date, s.masterServiceId());
        return slots.stream().map(slot -> slot.startsAt().toLocalTime()).sorted().toList();
    }

    private long extrasRowCount(UUID masterId) {
        return jdbc.queryForObject("SELECT count(*) FROM schedule_extra_hours WHERE master_id = ?", Long.class, masterId);
    }

    @Test
    @DisplayName("should offer slots and open the client calendar day when date has only extra hours")
    void should_offerSlotsAndOpenTheClientCalendarDay_when_dateHasOnlyExtraHours() {
        Seed s = seedMasterWithService(60);
        addWindows(s, MONDAY, iv(10, 0, 12, 0));

        assertThat(slotStarts(s, MONDAY)).containsExactly(LocalTime.of(10, 0), LocalTime.of(10, 30), LocalTime.of(11, 0));
        List<MasterWorkingDayResponse> days = slotServiceWithTodayBefore(MONDAY)
                .getBookableWorkingDays(s.masterId(), MONDAY, MONDAY.plusDays(1), s.masterServiceId());
        assertThat(days).extracting(MasterWorkingDayResponse::working).containsExactly(true, false);
        assertThat(masterScheduleService.getClientWorkingDays(s.masterId(), MONDAY, MONDAY.plusDays(1)))
                .extracting(MasterWorkingDayResponse::working).containsExactly(true, false);
    }

    @Test
    @DisplayName("should extend the base grid when extra window touches the template end")
    void should_extendTheBaseGrid_when_extraWindowTouchesTheTemplateEnd() {
        Seed s = seedMasterWithService(60);
        template(s, MONDAY, iv(9, 0, 18, 0));
        addWindows(s, MONDAY, iv(9, 0, 19, 30));

        assertThat(slotStarts(s, MONDAY))
                .contains(LocalTime.of(17, 0), LocalTime.of(17, 30), LocalTime.of(18, 0), LocalTime.of(18, 30))
                .doesNotContain(LocalTime.of(19, 0));
        EffectiveDayResponse day = masterScheduleService.resolveEffectiveDay(s.masterId(), MONDAY);
        assertThat(day.intervals()).as("base fields stay the base").containsExactly(iv(9, 0, 18, 0));
        assertThat(day.extra().intervals()).containsExactly(iv(18, 0, 19, 30));
        assertThat(day.availableIntervals()).containsExactly(iv(9, 0, 19, 30));
    }

    @Test
    @DisplayName("should restart the grid at the extra window when it is disjoint from the base")
    void should_restartTheGridAtTheExtraWindow_when_itIsDisjointFromTheBase() {
        Seed s = seedMasterWithService(60);
        template(s, MONDAY, iv(9, 0, 18, 0));
        addWindows(s, MONDAY, iv(18, 15, 19, 45));

        assertThat(slotStarts(s, MONDAY)).contains(LocalTime.of(18, 15), LocalTime.of(18, 45))
                .doesNotContain(LocalTime.of(18, 0), LocalTime.of(18, 30));
    }

    @Test
    @DisplayName("should open the break when extra window covers the base break")
    void should_openTheBreak_when_extraWindowCoversTheBaseBreak() {
        Seed s = seedMasterWithService(60);
        template(s, MONDAY, iv(9, 0, 13, 0), iv(14, 0, 18, 0));
        addWindows(s, MONDAY, iv(13, 0, 14, 0));

        assertThat(slotStarts(s, MONDAY)).contains(LocalTime.of(12, 30), LocalTime.of(13, 0), LocalTime.of(13, 30));
        assertThat(masterScheduleService.resolveEffectiveDay(s.masterId(), MONDAY).availableIntervals())
                .containsExactly(iv(9, 0, 18, 0));
    }

    @Test
    @DisplayName("should re merge with the new base when a template is applied after the extras")
    void should_reMergeWithTheNewBase_when_aTemplateIsAppliedAfterTheExtras() {
        Seed s = seedMasterWithService(60);
        addWindows(s, MONDAY, iv(10, 0, 12, 0));
        assertThat(slotStarts(s, MONDAY)).startsWith(LocalTime.of(10, 0));

        template(s, MONDAY, iv(9, 0, 18, 0));

        assertThat(masterScheduleService.resolveEffectiveDay(s.masterId(), MONDAY).availableIntervals())
                .as("extras inside the new base merge away visually").containsExactly(iv(9, 0, 18, 0));
        assertThat(extrasRowCount(s.masterId())).as("the extras row itself is untouched").isEqualTo(1);
        assertThat(slotStarts(s, MONDAY)).contains(LocalTime.of(9, 0), LocalTime.of(17, 0));
    }

    @Test
    @DisplayName("should extend the new base when a template ends inside the extras")
    void should_extendTheNewBase_when_aTemplateEndsInsideTheExtras() {
        Seed s = seedMasterWithService(60);
        addWindows(s, MONDAY, iv(18, 0, 20, 0));

        template(s, MONDAY, iv(9, 0, 18, 0));

        assertThat(masterScheduleService.resolveEffectiveDay(s.masterId(), MONDAY).availableIntervals())
                .containsExactly(iv(9, 0, 20, 0));
    }

    @Test
    @DisplayName("should keep the shortening and the extra when a narrowing override follows an add")
    void should_keepTheShorteningAndTheExtra_when_aNarrowingOverrideFollowsAnAdd() {
        Seed s = seedMasterWithService(60);
        template(s, MONDAY, iv(9, 0, 18, 0));
        addWindows(s, MONDAY, iv(9, 0, 19, 30));

        masterScheduleService.upsertOverride(s.actorId(), s.masterId(),
                new ScheduleOverrideRequest(MONDAY, ScheduleExceptionKind.CUSTOM_HOURS, List.of(iv(12, 0, 18, 0))));

        assertThat(masterScheduleService.resolveEffectiveDay(s.masterId(), MONDAY).availableIntervals())
                .containsExactly(iv(12, 0, 19, 30));
        assertThat(slotStarts(s, MONDAY)).doesNotContain(LocalTime.of(9, 0)).contains(LocalTime.of(12, 0));
    }

    @Test
    @DisplayName("should offer both parts starts when later template makes the day mixed")
    void should_offerBothPartsStarts_when_laterTemplateMakesTheDayMixed() {
        Seed s = seedMasterWithService(60);
        extraHoursService.addExtraHours(s.actorId(), s.masterId(), MONDAY,
                new AddExtraHoursRequest(WeekdayMode.EXPLICIT_TIMES, null, List.of(LocalTime.of(19, 0))));

        template(s, MONDAY, iv(9, 0, 11, 0));

        EffectiveDayResponse day = masterScheduleService.resolveEffectiveDay(s.masterId(), MONDAY);
        assertThat(day.availableTimes()).containsExactly(LocalTime.of(19, 0));
        assertThat(day.availableWindows()).containsExactly(iv(9, 0, 11, 0));
        assertThat(slotStarts(s, MONDAY)).containsExactly(LocalTime.of(9, 0), LocalTime.of(9, 30),
                LocalTime.of(10, 0), LocalTime.of(19, 0));
    }

    @Test
    @DisplayName("should offer only declared times when extras are explicit on a day off")
    void should_offerOnlyDeclaredTimes_when_extrasAreExplicitOnADayOff() {
        Seed s = seedMasterWithService(60);
        masterScheduleService.upsertOverride(s.actorId(), s.masterId(),
                new ScheduleOverrideRequest(MONDAY, ScheduleExceptionKind.DAY_OFF, null));
        extraHoursService.addExtraHours(s.actorId(), s.masterId(), MONDAY,
                new AddExtraHoursRequest(WeekdayMode.EXPLICIT_TIMES, null,
                        List.of(LocalTime.of(15, 0), LocalTime.of(12, 0))));

        assertThat(slotStarts(s, MONDAY)).containsExactly(LocalTime.of(12, 0), LocalTime.of(15, 0));
    }

    @Test
    @DisplayName("should offer no start in the missing hour when extra window spans the spring forward gap")
    void should_offerNoStartInTheMissingHour_when_extraWindowSpansTheSpringForwardGap() {
        Seed s = seedMasterWithService(30);
        LocalDate springForward = LocalDate.of(2024, 3, 31);
        addWindows(s, springForward, iv(2, 30, 4, 30));

        List<LocalTime> starts = slotStarts(s, springForward);

        assertThat(starts).contains(LocalTime.of(2, 30)).contains(LocalTime.of(4, 0))
                .doesNotContain(LocalTime.of(3, 0), LocalTime.of(3, 30));
    }
}
