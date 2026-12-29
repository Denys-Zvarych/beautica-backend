package com.beautica.search;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.dto.CreateBookingRequest;
import com.beautica.booking.service.BookingService;
import com.beautica.booking.service.ScheduleOverrideConflictService;
import com.beautica.booking.service.SlotCalculationService;
import com.beautica.common.DateRange;
import com.beautica.common.TimeZones;
import com.beautica.master.dto.ScheduleOverrideRequest;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.ScheduleExceptionKind;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.master.timeblock.dto.TimeBlockRequest;
import com.beautica.master.timeblock.service.MasterTimeBlockService;
import com.beautica.search.service.StrictBookableResolver;
import com.beautica.search.service.StrictBookableResolver.StrictBookableSet;
import com.beautica.support.BookableMasterSeeder;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Shared context and fixtures of {@code FreeInPeriodIT} and {@code FreeInPeriodCacheIT} (phase 766): one Spring
 * context with a fixed {@code Clock} bean, moved only by a test. Occupancy and hours are written through the real
 * services; providers and their services are seeded with {@link BookableMasterSeeder}.
 */
@Import(AbstractFreeInPeriodIT.ClockBean.class)
abstract class AbstractFreeInPeriodIT extends AbstractIntegrationTest {

    /** 2027-03-01 10:00 Kyiv: both 2027 clock changes and today + 730 are ahead of it. */
    static final Instant NOW = ZonedDateTime.of(2027, 3, 1, 10, 0, 0, 0, TimeZones.KYIV).toInstant();

    static class ClockBean {

        /** Named {@code systemClock} so it replaces the production bean (see {@code ClockOverrideTest}). */
        @Bean
        MutableTestClock systemClock() {
            return new MutableTestClock(NOW);
        }
    }

    record Pro(UUID masterId, UUID userId, UUID assignmentId, UUID definitionId) {
    }

    @Autowired
    MutableTestClock clock;

    @Autowired
    StrictBookableResolver resolver;

    @Autowired
    SlotCalculationService slotCalculationService;

    @Autowired
    ScheduleOverrideConflictService scheduleService;

    @Autowired
    BookingService bookingService;

    @Autowired
    MasterTimeBlockService timeBlockService;

    @Autowired
    CacheManager caches;

    @BeforeEach
    void resetClock() {
        clock.set(NOW);
    }

    LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), TimeZones.KYIV);
    }

    static ZonedDateTime kyiv(LocalDate date, int hour, int minute) {
        return ZonedDateTime.of(date, LocalTime.of(hour, minute), TimeZones.KYIV);
    }

    static DateRange period(LocalDate from, LocalDate to) {
        return new DateRange(from, to);
    }

    static DateRange day(LocalDate date) {
        return new DateRange(date, date);
    }

    static WorkIntervalDto window(String start, String end) {
        return new WorkIntervalDto(LocalTime.parse(start), LocalTime.parse(end));
    }

    // ── providers and services ──────────────────────────────────────────────────────────────

    Pro pro() {
        UUID masterId = BookableMasterSeeder.insertIndependentMaster(jdbcTemplate, "Freda");
        UUID definitionId = BookableMasterSeeder.assignNewIndependentService(jdbcTemplate, masterId);
        UUID userId = jdbcTemplate.queryForObject("SELECT user_id FROM masters WHERE id = ?", UUID.class, masterId);
        return new Pro(masterId, userId, assignmentOf(masterId, definitionId), definitionId);
    }

    /** A second service of the same provider. */
    Pro anotherService(Pro pro, int minutes) {
        UUID definitionId = BookableMasterSeeder.assignNewIndependentService(jdbcTemplate, pro.masterId());
        Pro second = new Pro(pro.masterId(), pro.userId(), assignmentOf(pro.masterId(), definitionId), definitionId);
        duration(second, minutes, 0);
        return second;
    }

    void duration(Pro pro, int minutes, int bufferAfter) {
        jdbcTemplate.update("UPDATE service_definitions SET base_duration_minutes = ?, buffer_minutes_after = ? "
                + "WHERE id = ?", minutes, bufferAfter, pro.definitionId());
    }

    UUID assignmentOf(UUID masterId, UUID definitionId) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM master_services WHERE master_id = ? AND service_def_id = ?",
                UUID.class, masterId, definitionId);
    }

    UUID client() {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, first_name, last_name, is_active, "
                + "email_verified) VALUES (?, ?, ?, 'CLIENT', 'Klara', 'Klara', true, true)",
                id, "client-" + id + "@beautica.test",
                new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(4).encode("test-password"));
        return id;
    }

    // ── writes through the real services ────────────────────────────────────────────────────

    void hours(Pro pro, LocalDate date, WorkIntervalDto... windows) {
        override(pro, new ScheduleOverrideRequest(date, ScheduleExceptionKind.CUSTOM_HOURS, Arrays.asList(windows)));
    }

    void declared(Pro pro, LocalDate date, String... times) {
        override(pro, new ScheduleOverrideRequest(date, ScheduleExceptionKind.CUSTOM_HOURS,
                WeekdayMode.EXPLICIT_TIMES, null, Arrays.stream(times).map(LocalTime::parse).toList()));
    }

    void dayOff(Pro pro, LocalDate date) {
        override(pro, new ScheduleOverrideRequest(date, ScheduleExceptionKind.DAY_OFF, null));
    }

    private void override(Pro pro, ScheduleOverrideRequest request) {
        scheduleService.applyOverrideWithConflictHandling(pro.userId(), pro.masterId(), request);
    }

    UUID book(UUID clientId, Pro pro, ZonedDateTime startsAt) {
        return bookingService.createBooking(clientId, null, new CreateBookingRequest(
                pro.masterId(), pro.assignmentId(), startsAt, null, null, false)).id();
    }

    void book(Pro pro, ZonedDateTime startsAt) {
        book(client(), pro, startsAt);
    }

    UUID note(Pro pro, ZonedDateTime from, ZonedDateTime to) {
        return timeBlockService.create(pro.userId(), pro.masterId(),
                new TimeBlockRequest(from.toOffsetDateTime(), to.toOffsetDateTime(), "busy")).id();
    }

    // ── verdicts ────────────────────────────────────────────────────────────────────────────

    StrictBookableSet resolve(DateRange period, Pro... pros) {
        List<UUID> ids = Arrays.stream(pros).map(Pro::masterId).distinct().toList();
        return resolver.resolve(ids, "free-in-period-it", period);
    }

    /** The reference answer: the slot list has a time on one of the period's days (a past day has none). */
    boolean slotListHasTime(Pro pro, DateRange period) {
        LocalDate from = period.from().isBefore(today()) ? today() : period.from();
        for (LocalDate d = from; !d.isAfter(period.to()); d = d.plusDays(1)) {
            if (!slotCalculationService.getAvailableSlots(pro.masterId(), d, pro.assignmentId()).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    void clearCaches() {
        caches.getCacheNames().forEach(name -> caches.getCache(name).clear());
    }
}
