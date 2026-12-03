package com.beautica.master;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.common.TimeZones;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.dto.ScheduleOverrideRequest;
import com.beautica.master.dto.WeeklyScheduleDayRequest;
import com.beautica.master.dto.WeeklyScheduleRequest;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.ScheduleExceptionKind;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.master.service.ScheduleDateMath;
import com.beautica.support.HeldDbLock;
import com.beautica.support.LockWaiters;
import com.beautica.support.SlotResponses;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.beautica.support.ScheduleTestFixtures.SeededSalon;
import com.beautica.support.ScheduleTestFixtures;
import com.beautica.support.ScheduleTestFixtures.Actor;
import com.beautica.support.ScheduleTestFixtures.SeededMaster;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B581 (SCH-D12 / SCH-52 / SCH-53, BOOK-E12 / BOOK-D14) — a weekly-template POST/PUT silently deletes the
 * master's per-date overrides dated {@code [max(validFrom, today), effectiveTo]} under the per-master advisory
 * lock, and never touches bookings or extra hours. Full HTTP stack, real Postgres.
 *
 * <p>Seeding goes through the real APIs (templates, overrides, extra hours, slots, client cancel). Raw SQL is
 * used ONLY for what the product cannot produce: users/masters/salons/services (as every sibling IT), the
 * CONFIRMED booking (no staff endpoint is needed to prove the point; same as {@code MasterExtraHoursIT}), and
 * the PAST-dated override (the API rejects {@code date < today}, SCH-06).
 *
 * <p>Time: the app uses the real Kyiv clock, so every date is relative to {@code today} (+3 and later), computed per test.
 */
@DisplayName("Weekly template save replaces overrides in its range (B581, SCH-D12) — real Postgres")
class WeeklyScheduleReplacesOverridesIT extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/masters";
    /**
     * Dates are derived per test in {@link #initScheduleFixtures()} from the SAME Kyiv clock the app uses
     * ({@link ScheduleDateMath#today()}), never from a class-load-time {@code LocalDate.now()}: a static captured
     * before a Kyiv-midnight crossing would put {@code today}-anchored dates (validFrom = today, yesterday's
     * past override) a day off. Everything else sits at today+3 or later, so a crossing DURING a test (about one
     * second wide) cannot move a date across the past/future boundary except the one test whose
     * template starts exactly today.
     */
    private LocalDate today;
    /** Template window of the prod reproduction: [today+3, today+40] (the prod case was 29.11-31.12). */
    private LocalDate tplFrom;
    private LocalDate tplTo;
    /** Replaced dates (the three prod override kinds): CUSTOM 09-20, discrete 09:00, DAY_OFF. */
    private LocalDate dCustom;
    private LocalDate dTimes;
    private LocalDate dDayOff;
    private static final LocalTime TEMPLATE_FIRST_START = LocalTime.of(14, 30);

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private ScheduleDateMath dateMath;

    @org.springframework.beans.factory.annotation.Value("${app.rate-limit.schedule-override-write-capacity:50}")
    private long overrideWriteCapacity;

    // ══════════════════════════════════════════════════════════════════════════════════
    // Fixtures (shared raw-SQL seeding: ScheduleTestFixtures)
    // ══════════════════════════════════════════════════════════════════════════════════

    private ScheduleTestFixtures fixtures;

    @BeforeEach
    void initScheduleFixtures() {
        today = dateMath.today();
        tplFrom = today.plusDays(3);
        tplTo = today.plusDays(40);
        dCustom = tplFrom.plusDays(1);
        dTimes = tplFrom.plusDays(2);
        dDayOff = tplFrom.plusDays(10);
        fixtures = new ScheduleTestFixtures(jdbcTemplate, "b581", this::testCityId, this::resolveUnusedServiceTypeId);
    }

    private Actor seedUser(Role role) {
        return fixtures.seedUser(role);
    }

    private SeededMaster seedIndependentMaster() {
        return fixtures.seedIndependentMaster();
    }

    private UUID createMasterService(SeededMaster master, String serviceName) {
        return fixtures.createMasterService(master, serviceName);
    }

    private SeededSalon seedSalon() {
        return fixtures.seedSalon();
    }

    private SeededMaster seedSalonMaster(SeededSalon salon) {
        return fixtures.seedSalonMaster(salon);
    }

    private UUID insertConfirmedBooking(UUID clientId, UUID masterId, UUID masterServiceId, LocalDate date,
                                        LocalTime start) {
        return fixtures.insertConfirmedBooking(clientId, masterId, masterServiceId, date, start);
    }

    private static WorkIntervalDto iv(int fromH, int fromM, int toH, int toM) {
        return new WorkIntervalDto(LocalTime.of(fromH, fromM), LocalTime.of(toH, toM));
    }

    private static WorkIntervalDto templateInterval() {
        return iv(14, 30, 18, 30);
    }

    private HttpHeaders auth(Actor actor) {
        HttpHeaders headers = new HttpHeaders();
        if (actor != null) {
            headers.setBearerAuth(jwtTokenProvider.generateAccessToken(actor.userId(), actor.email(), actor.role()));
        }
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    // ── HTTP helpers ──────────────────────────────────────────────────────────────────

    private ResponseEntity<String> exchange(HttpMethod method, String path, Actor actor, Object body)
            throws Exception {
        String json = body == null ? null : objectMapper.writeValueAsString(body);
        return restTemplate.exchange(BASE + path, method, new HttpEntity<>(json, auth(actor)), String.class);
    }

    private JsonNode data(ResponseEntity<String> response) throws Exception {
        return objectMapper.readTree(response.getBody()).path("data");
    }

    private static WeeklyScheduleRequest weekRequest(LocalDate from, LocalDate to, WorkIntervalDto interval) {
        List<WeeklyScheduleDayRequest> days = IntStream.rangeClosed(1, 7)
                .mapToObj(dow -> new WeeklyScheduleDayRequest(dow, List.of(interval)))
                .toList();
        return new WeeklyScheduleRequest(from, to, days);
    }

    private ResponseEntity<String> postTemplate(UUID masterId, Actor actor, LocalDate from, LocalDate to)
            throws Exception {
        return exchange(HttpMethod.POST, "/" + masterId + "/weekly-schedules", actor,
                weekRequest(from, to, templateInterval()));
    }

    private ResponseEntity<String> putTemplate(UUID masterId, Actor actor, UUID scheduleId, LocalDate from,
                                               LocalDate to) throws Exception {
        return exchange(HttpMethod.PUT, "/" + masterId + "/weekly-schedules/" + scheduleId, actor,
                weekRequest(from, to, templateInterval()));
    }

    /** A weekday sent as "off": no intervals, no times (the request builder omits such a day). */
    private static WeeklyScheduleDayRequest offDay(DayOfWeek dow) {
        return new WeeklyScheduleDayRequest(dow.getValue(), List.of());
    }

    private static WeeklyScheduleDayRequest hoursDay(DayOfWeek dow, WorkIntervalDto interval) {
        return new WeeklyScheduleDayRequest(dow.getValue(), List.of(interval));
    }

    /** Every weekday = the default template interval, except the weekdays in {@code special} (empty = off, omitted). */
    private static WeeklyScheduleRequest weekWith(LocalDate from, LocalDate to,
                                                  Map<DayOfWeek, WeeklyScheduleDayRequest> special) {
        List<WeeklyScheduleDayRequest> days = java.util.Arrays.stream(DayOfWeek.values())
                .map(dow -> special.getOrDefault(dow, hoursDay(dow, templateInterval())))
                .filter(day -> !(day.intervals() != null && day.intervals().isEmpty() && day.times() == null))
                .toList();
        return new WeeklyScheduleRequest(from, to, days);
    }

    private ResponseEntity<String> putDays(UUID masterId, Actor actor, UUID scheduleId, LocalDate from, LocalDate to,
                                           Map<DayOfWeek, WeeklyScheduleDayRequest> special) throws Exception {
        return exchange(HttpMethod.PUT, "/" + masterId + "/weekly-schedules/" + scheduleId, actor,
                weekWith(from, to, special));
    }

    private UUID createTemplateWith(UUID masterId, Actor actor, LocalDate from, LocalDate to,
                                    Map<DayOfWeek, WeeklyScheduleDayRequest> special) throws Exception {
        ResponseEntity<String> response = exchange(HttpMethod.POST, "/" + masterId + "/weekly-schedules", actor,
                weekWith(from, to, special));
        assertThat(response.getStatusCode()).as("seed template: " + response.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(data(response).path("id").asText());
    }

    /**
     * SCH-D12 option (f): a PUT that CHANGES every weekday (the default 14:30-18:30 interval plus an extra
     * 19:00-20:00 one), so every date of the range counts as changed. The first interval stays 14:30 so the
     * "template starts only" assertions hold.
     */
    private ResponseEntity<String> putChangedTemplate(UUID masterId, Actor actor, UUID scheduleId, LocalDate from,
                                                      LocalDate to) throws Exception {
        List<WeeklyScheduleDayRequest> days = IntStream.rangeClosed(1, 7)
                .mapToObj(dow -> new WeeklyScheduleDayRequest(dow, List.of(templateInterval(), iv(19, 0, 20, 0))))
                .toList();
        return exchange(HttpMethod.PUT, "/" + masterId + "/weekly-schedules/" + scheduleId, actor,
                new WeeklyScheduleRequest(from, to, days));
    }

    /** First date {@code >= from} that falls on {@code dow}. */
    private static LocalDate firstOn(DayOfWeek dow, LocalDate from) {
        return from.plusDays(Math.floorMod(dow.getValue() - from.getDayOfWeek().getValue(), 7));
    }

    /** A date of the template's second week (inside [tplFrom, tplTo]) on {@code dow}. */
    private LocalDate inRange(DayOfWeek dow) {
        return firstOn(dow, tplFrom.plusDays(7));
    }

    private UUID overrideId(UUID masterId, LocalDate date) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM schedule_exceptions WHERE master_id = ? AND date = ?", UUID.class, masterId, date);
    }

    private UUID createTemplate(UUID masterId, Actor actor, LocalDate from, LocalDate to) throws Exception {
        ResponseEntity<String> response = postTemplate(masterId, actor, from, to);
        assertThat(response.getStatusCode()).as("seed template: " + response.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(data(response).path("id").asText());
    }

    private void putOverride(UUID masterId, Actor actor, ScheduleOverrideRequest body) throws Exception {
        ResponseEntity<String> response =
                exchange(HttpMethod.PUT, "/" + masterId + "/overrides/" + body.date(), actor, body);
        assertThat(response.getStatusCode()).as("seed override " + body.date() + ": " + response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    private void seedCustomOverride(UUID masterId, Actor actor, LocalDate date, WorkIntervalDto interval)
            throws Exception {
        putOverride(masterId, actor,
                new ScheduleOverrideRequest(date, ScheduleExceptionKind.CUSTOM_HOURS, List.of(interval)));
    }

    private void seedTimesOverride(UUID masterId, Actor actor, LocalDate date, LocalTime time) throws Exception {
        putOverride(masterId, actor, new ScheduleOverrideRequest(date, ScheduleExceptionKind.CUSTOM_HOURS,
                WeekdayMode.EXPLICIT_TIMES, null, List.of(time)));
    }

    private void seedDayOffOverride(UUID masterId, Actor actor, LocalDate date) throws Exception {
        putOverride(masterId, actor, new ScheduleOverrideRequest(date, ScheduleExceptionKind.DAY_OFF, null));
    }

    private void seedExtras(UUID masterId, Actor actor, LocalDate date, WorkIntervalDto window) throws Exception {
        ResponseEntity<String> response = exchange(HttpMethod.POST,
                "/" + masterId + "/extra-hours/" + date + "/add", actor,
                new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(window), null));
        assertThat(response.getStatusCode()).as("seed extras " + date + ": " + response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    private JsonNode effectiveDays(UUID masterId, Actor actor, LocalDate from, LocalDate to) throws Exception {
        ResponseEntity<String> response = exchange(HttpMethod.GET, "/" + masterId + "/effective-schedule?from="
                + from + "&to=" + to, actor, null);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return data(response);
    }

    private JsonNode effectiveDay(UUID masterId, Actor actor, LocalDate date) throws Exception {
        return effectiveDays(masterId, actor, date, date).get(0);
    }

    private List<LocalTime> slotStarts(SeededMaster master, UUID masterServiceId, LocalDate date) throws Exception {
        ResponseEntity<String> response = exchange(HttpMethod.GET, "/" + master.masterId() + "/slots?date="
                + date + "&serviceId=" + masterServiceId, master.user(), null);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return SlotResponses.startsAt(data(response)).stream()
                .map(start -> start.withZoneSameInstant(TimeZones.KYIV).toLocalTime())
                .toList();
    }

    // ── DB probes ─────────────────────────────────────────────────────────────────────

    private List<LocalDate> overrideDates(UUID masterId) {
        return jdbcTemplate.queryForList(
                "SELECT date FROM schedule_exceptions WHERE master_id = ? ORDER BY date", LocalDate.class, masterId);
    }

    private List<UUID> overrideIds(UUID masterId) {
        return jdbcTemplate.queryForList(
                "SELECT id FROM schedule_exceptions WHERE master_id = ? ORDER BY date", UUID.class, masterId);
    }

    /** Every column of every extras row plus its child rows, as one comparable string per row. */
    private List<String> extrasSnapshot(UUID masterId) {
        return jdbcTemplate.queryForList("""
                SELECT e.id || '|' || e.date || '|' || e.mode || '|' || e.created_at || '|' || e.updated_at
                       || '|' || coalesce((SELECT string_agg(i.id || ':' || i.start_time || '-' || i.end_time,
                                                              ',' ORDER BY i.start_time)
                                           FROM schedule_extra_hours_intervals i WHERE i.extra_id = e.id), '')
                       || '|' || coalesce((SELECT string_agg(t.id || ':' || t.slot_time, ',' ORDER BY t.slot_time)
                                           FROM schedule_extra_hours_times t WHERE t.extra_id = e.id), '')
                FROM schedule_extra_hours e WHERE e.master_id = ? ORDER BY e.date
                """, String.class, masterId);
    }

    private String bookingStatus(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, bookingId);
    }

    private long outboxRows() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notification_outbox", Long.class);
    }

    private long bookingRows(UUID masterId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bookings WHERE master_id = ?", Long.class, masterId);
    }

    /** Past-dated override: the API rejects date &lt; today (SCH-06), so only SQL can produce one. */
    private LocalDate seedPastOverrideBySql(UUID masterId) {
        LocalDate yesterday = today.minusDays(1);
        jdbcTemplate.update("INSERT INTO schedule_exceptions (id, master_id, date, kind, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'DAY_OFF', NOW(), NOW())", UUID.randomUUID(), masterId, yesterday);
        return yesterday;
    }

    /** The three prod override kinds on the three replaced dates, written through the real override API. */
    private void seedProdOverrides(SeededMaster m) throws Exception {
        seedCustomOverride(m.masterId(), m.user(), dCustom, iv(9, 0, 20, 0));
        seedTimesOverride(m.masterId(), m.user(), dTimes, LocalTime.of(9, 0));
        seedDayOffOverride(m.masterId(), m.user(), dDayOff);
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Core behaviour
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("replace semantics")
    class ReplaceSemantics {

        @Test
        @DisplayName("12.12 regression: a PUT that changes neither days nor range keeps every override and its booking's date stays working")
        void should_keepOverrides_when_putChangesNeitherDaysNorRange() throws Exception {
            SeededMaster m = seedIndependentMaster();
            Actor client = seedUser(Role.CLIENT);
            UUID masterServiceId = createMasterService(m, "Manicure 12.12");
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            seedProdOverrides(m);
            LocalDate saturday = inRange(DayOfWeek.SATURDAY);
            seedDayOffOverride(m.masterId(), m.user(), saturday);
            UUID booking = insertConfirmedBooking(client.userId(), m.masterId(), masterServiceId, dCustom,
                    LocalTime.of(10, 0));
            List<UUID> idsBefore = overrideIds(m.masterId());
            assertThat(idsBefore).as("precondition: overrides exist").hasSizeGreaterThanOrEqualTo(3);

            ResponseEntity<String> response = putTemplate(m.masterId(), m.user(), scheduleId, tplFrom, tplTo);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideIds(m.masterId())).as("same override rows, nothing deleted").isEqualTo(idsBefore);
            assertThat(effectiveDay(m.masterId(), m.user(), saturday).path("source").asText())
                    .isEqualTo("OVERRIDE_DAY_OFF");
            JsonNode bookedDay = effectiveDay(m.masterId(), m.user(), dCustom);
            assertThat(bookedDay.path("source").asText()).isEqualTo("OVERRIDE_CUSTOM");
            assertThat(bookedDay.path("intervals").get(0).path("startTime").asText())
                    .as("the booked date stays working on its override hours").startsWith("09:00");
            assertThat(bookingStatus(booking)).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("a PUT that changes only Monday replaces the Monday overrides; Tuesday and Saturday overrides keep their ids")
        void should_replaceOnlyChangedWeekdayOverrides_when_putChangesOneWeekday() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            LocalDate monday = inRange(DayOfWeek.MONDAY);
            LocalDate nextMonday = monday.plusDays(7);
            LocalDate tuesday = inRange(DayOfWeek.TUESDAY);
            LocalDate saturday = inRange(DayOfWeek.SATURDAY);
            seedDayOffOverride(m.masterId(), m.user(), monday);
            seedCustomOverride(m.masterId(), m.user(), nextMonday, iv(9, 0, 12, 0));
            seedDayOffOverride(m.masterId(), m.user(), tuesday);
            seedDayOffOverride(m.masterId(), m.user(), saturday);
            UUID tuesdayId = overrideId(m.masterId(), tuesday);
            UUID saturdayId = overrideId(m.masterId(), saturday);

            ResponseEntity<String> response = putDays(m.masterId(), m.user(), scheduleId, tplFrom, tplTo,
                    Map.of(DayOfWeek.MONDAY, hoursDay(DayOfWeek.MONDAY, iv(15, 0, 19, 0))));

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).containsExactlyInAnyOrder(tuesday, saturday);
            assertThat(overrideId(m.masterId(), tuesday)).isEqualTo(tuesdayId);
            assertThat(overrideId(m.masterId(), saturday)).isEqualTo(saturdayId);
        }

        @Test
        @DisplayName("a weekday flipping working -> off and then off -> working replaces its overrides each time")
        void should_replace_when_weekdayFlipsWorkingOrOff() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            LocalDate monday = inRange(DayOfWeek.MONDAY);
            LocalDate tuesday = inRange(DayOfWeek.TUESDAY);
            seedCustomOverride(m.masterId(), m.user(), monday, iv(9, 0, 12, 0));
            seedCustomOverride(m.masterId(), m.user(), tuesday, iv(9, 0, 12, 0));

            ResponseEntity<String> toOff = putDays(m.masterId(), m.user(), scheduleId, tplFrom, tplTo,
                    Map.of(DayOfWeek.MONDAY, offDay(DayOfWeek.MONDAY)));

            assertThat(toOff.getStatusCode()).as(toOff.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).as("working -> off replaced Monday only").containsExactly(tuesday);

            seedCustomOverride(m.masterId(), m.user(), monday, iv(9, 0, 12, 0));
            ResponseEntity<String> toWorking = putDays(m.masterId(), m.user(), scheduleId, tplFrom, tplTo, Map.of());

            assertThat(toWorking.getStatusCode()).as(toWorking.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).as("off -> working replaced Monday only").containsExactly(tuesday);
        }

        @Test
        @DisplayName("a weekday flipping INTERVAL -> EXPLICIT_TIMES replaces its overrides, a neighbour weekday keeps its own")
        void should_replace_when_weekdayModeFlipsToExplicitTimes() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            LocalDate tuesday = inRange(DayOfWeek.TUESDAY);
            LocalDate wednesday = inRange(DayOfWeek.WEDNESDAY);
            seedDayOffOverride(m.masterId(), m.user(), tuesday);
            seedDayOffOverride(m.masterId(), m.user(), wednesday);

            ResponseEntity<String> response = putDays(m.masterId(), m.user(), scheduleId, tplFrom, tplTo,
                    Map.of(DayOfWeek.TUESDAY, new WeeklyScheduleDayRequest(DayOfWeek.TUESDAY.getValue(),
                            WeekdayMode.EXPLICIT_TIMES, null, List.of(LocalTime.of(10, 0)))));

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).containsExactly(wednesday);
        }

        @Test
        @DisplayName("a PUT changing only the display-only window bounds keeps the overrides")
        void should_keepOverrides_when_onlyDisplayWindowChanges() throws Exception {
            SeededMaster m = seedIndependentMaster();
            LocalDate monday = inRange(DayOfWeek.MONDAY);
            UUID scheduleId = createTemplateWith(m.masterId(), m.user(), tplFrom, tplTo, Map.of(DayOfWeek.MONDAY,
                    new WeeklyScheduleDayRequest(1, WeekdayMode.INTERVAL, List.of(templateInterval()), null,
                            LocalTime.of(14, 0), LocalTime.of(19, 0))));
            seedDayOffOverride(m.masterId(), m.user(), monday);
            List<UUID> before = overrideIds(m.masterId());

            ResponseEntity<String> response = putDays(m.masterId(), m.user(), scheduleId, tplFrom, tplTo,
                    Map.of(DayOfWeek.MONDAY,
                            new WeeklyScheduleDayRequest(1, WeekdayMode.INTERVAL, List.of(templateInterval()), null,
                                    LocalTime.of(13, 0), LocalTime.of(20, 0))));

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideIds(m.masterId())).isEqualTo(before);
        }

        @Test
        @DisplayName("extending validTo replaces overrides only on the newly covered dates; earlier and later ones stay")
        void should_replaceNewlyCoveredDatesOnly_when_rangeExtended() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            LocalDate inside = tplFrom.plusDays(5);
            LocalDate newly1 = tplTo.plusDays(5);
            LocalDate newly2 = tplTo.plusDays(10);
            LocalDate beyond = tplTo.plusDays(20);
            for (LocalDate date : List.of(inside, newly1, newly2, beyond)) {
                seedDayOffOverride(m.masterId(), m.user(), date);
            }

            ResponseEntity<String> response = putTemplate(m.masterId(), m.user(), scheduleId, tplFrom,
                    tplTo.plusDays(14));

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).containsExactly(inside, beyond);
        }

        @Test
        @DisplayName("moving a future validFrom earlier replaces overrides on the newly covered dates only")
        void should_replaceNewlyCoveredDates_when_futureValidFromMovedEarlier() throws Exception {
            SeededMaster m = seedIndependentMaster();
            LocalDate oldFrom = tplFrom.plusDays(10);
            UUID scheduleId = createTemplate(m.masterId(), m.user(), oldFrom, tplTo);
            LocalDate newlyCovered = tplFrom.plusDays(4);
            LocalDate alreadyCovered = oldFrom.plusDays(2);
            seedDayOffOverride(m.masterId(), m.user(), newlyCovered);
            seedDayOffOverride(m.masterId(), m.user(), alreadyCovered);

            ResponseEntity<String> response = putTemplate(m.masterId(), m.user(), scheduleId, tplFrom.plusDays(2),
                    tplTo);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).containsExactly(alreadyCovered);
        }

        @Test
        @DisplayName("shrinking validTo keeps overrides both inside the new range and on the dates that leave it")
        void should_keepOverrides_when_rangeShrinks() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            LocalDate inside = tplFrom.plusDays(5);
            LocalDate leaving = tplTo.minusDays(2);
            seedDayOffOverride(m.masterId(), m.user(), inside);
            seedDayOffOverride(m.masterId(), m.user(), leaving);

            ResponseEntity<String> response = putTemplate(m.masterId(), m.user(), scheduleId, tplFrom,
                    tplTo.minusDays(10));

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).containsExactly(inside, leaving);
        }

        @Test
        @DisplayName("an open-ended template re-saved open-ended keeps every override, near and far")
        void should_keepOverrides_when_openEndedResavedOpenEnded() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, null);
            seedDayOffOverride(m.masterId(), m.user(), tplFrom.plusDays(5));
            seedDayOffOverride(m.masterId(), m.user(), today.plusDays(200));
            List<UUID> before = overrideIds(m.masterId());

            ResponseEntity<String> response = putTemplate(m.masterId(), m.user(), scheduleId, tplFrom, null);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideIds(m.masterId())).isEqualTo(before);
        }

        @Test
        @DisplayName("an open-ended template that becomes bounded (days unchanged) keeps every override")
        void should_keepOverrides_when_openEndedBecomesBounded() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, null);
            seedDayOffOverride(m.masterId(), m.user(), tplFrom.plusDays(5));
            seedDayOffOverride(m.masterId(), m.user(), today.plusDays(200));
            List<UUID> before = overrideIds(m.masterId());

            ResponseEntity<String> response = putTemplate(m.masterId(), m.user(), scheduleId, tplFrom, tplTo);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideIds(m.masterId())).isEqualTo(before);
        }

        @Test
        @DisplayName("POST (create) clears overrides that predate the first template of the master")
        void should_replaceOverrides_when_templateCreatedViaPost() throws Exception {
            SeededMaster m = seedIndependentMaster();
            seedProdOverrides(m);

            ResponseEntity<String> response = postTemplate(m.masterId(), m.user(), tplFrom, tplTo);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.CREATED);
            assertThat(overrideDates(m.masterId())).isEmpty();
            assertThat(effectiveDay(m.masterId(), m.user(), dDayOff).path("source").asText())
                    .as("the former day off now follows the template").isEqualTo("TEMPLATE");
        }

        @Test
        @DisplayName("an override dated in the past is kept (history, SCH-06)")
        void should_keepPastOverride_when_templateSaved() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), today, tplTo);
            LocalDate past = seedPastOverrideBySql(m.masterId());
            seedDayOffOverride(m.masterId(), m.user(), today.plusDays(2));

            ResponseEntity<String> response = putChangedTemplate(m.masterId(), m.user(), scheduleId, today, tplTo);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).as("only the past row survives").containsExactly(past);
        }

        @Test
        @DisplayName("overrides before validFrom and after validTo are kept; only the range is cleared")
        void should_keepOverridesOutsideRange_when_templateSaved() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            LocalDate before = tplFrom.minusDays(1);
            LocalDate after = tplTo.plusDays(3);
            seedDayOffOverride(m.masterId(), m.user(), before);
            seedProdOverrides(m);
            seedDayOffOverride(m.masterId(), m.user(), after);
            seedDayOffOverride(m.masterId(), m.user(), tplFrom);
            seedDayOffOverride(m.masterId(), m.user(), tplTo);

            ResponseEntity<String> response = putChangedTemplate(m.masterId(), m.user(), scheduleId, tplFrom, tplTo);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId()))
                    .as("both boundary dates (validFrom, validTo) are inside the range and cleared")
                    .containsExactly(before, after);
        }

        @Test
        @DisplayName("ANOTHER master's overrides on the very same dates are untouched")
        void should_keepOtherMastersOverrides_when_templateSaved() throws Exception {
            SeededMaster m = seedIndependentMaster();
            SeededMaster other = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            seedProdOverrides(m);
            seedCustomOverride(other.masterId(), other.user(), dCustom, iv(9, 0, 20, 0));
            seedDayOffOverride(other.masterId(), other.user(), dDayOff);
            List<UUID> otherBefore = overrideIds(other.masterId());

            ResponseEntity<String> response = putChangedTemplate(m.masterId(), m.user(), scheduleId, tplFrom, tplTo);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).isEmpty();
            assertThat(overrideIds(other.masterId())).as("same row ids, nothing deleted").isEqualTo(otherBefore);
            assertThat(effectiveDay(other.masterId(), other.user(), dCustom).path("source").asText())
                    .isEqualTo("OVERRIDE_CUSTOM");
        }

        @Test
        @DisplayName("an override written AFTER the save keeps normal precedence and wins over the template")
        void should_letLaterOverrideWin_when_writtenAfterTemplateSave() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            seedProdOverrides(m);
            assertThat(putChangedTemplate(m.masterId(), m.user(), scheduleId, tplFrom, tplTo).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).as("the save replaced the seeded overrides").isEmpty();

            seedCustomOverride(m.masterId(), m.user(), dCustom, iv(10, 0, 12, 0));

            JsonNode day = effectiveDay(m.masterId(), m.user(), dCustom);
            assertThat(day.path("source").asText()).isEqualTo("OVERRIDE_CUSTOM");
            assertThat(day.path("intervals").get(0).path("startTime").asText()).startsWith("10:00");
            assertThat(day.path("intervals").get(0).path("endTime").asText()).startsWith("12:00");
        }

        @Test
        @DisplayName("extra hours are byte-identical before and after a template save (SCH-47)")
        void should_leaveExtrasByteIdentical_when_templateSaved() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            seedProdOverrides(m);
            seedExtras(m.masterId(), m.user(), dCustom, iv(20, 30, 21, 30));
            seedExtras(m.masterId(), m.user(), tplFrom.plusDays(5), iv(19, 0, 21, 0));
            seedExtras(m.masterId(), m.user(), tplTo.plusDays(2), iv(10, 0, 11, 0));
            List<String> before = extrasSnapshot(m.masterId());
            assertThat(before).as("precondition: three extras rows").hasSize(3);

            ResponseEntity<String> response = putChangedTemplate(m.masterId(), m.user(), scheduleId, tplFrom, tplTo);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).as("the save did run").isEmpty();
            assertThat(extrasSnapshot(m.masterId())).isEqualTo(before);
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Bookings are never touched (SCH-53 / BOOK-E12 / BOOK-D14)
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("bookings on a replaced date")
    class BookingsKept {

        @Test
        @DisplayName("CONFIRMED 10:00 booking stays CONFIRMED, no outbox row; /slots = template starts only, also after the booking is cancelled")
        void should_keepConfirmedBookingAndOfferTemplateStartsOnly_when_overrideReplaced() throws Exception {
            SeededMaster m = seedIndependentMaster();
            Actor client = seedUser(Role.CLIENT);
            UUID masterServiceId = createMasterService(m, "Manicure B581");
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            seedCustomOverride(m.masterId(), m.user(), dCustom, iv(9, 0, 20, 0));
            UUID booking = insertConfirmedBooking(client.userId(), m.masterId(), masterServiceId, dCustom,
                    LocalTime.of(10, 0));
            assertThat(slotStarts(m, masterServiceId, dCustom)).as("warm cache: override hours are bookable")
                    .contains(LocalTime.of(9, 0), LocalTime.of(14, 0));
            long outboxBefore = outboxRows();

            ResponseEntity<String> response = putChangedTemplate(m.masterId(), m.user(), scheduleId, tplFrom, tplTo);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(m.masterId())).as("override deleted").isEmpty();
            assertThat(bookingStatus(booking)).as("booking untouched").isEqualTo("CONFIRMED");
            assertThat(outboxRows()).as("no notification is enqueued by a range apply").isEqualTo(outboxBefore);
            List<LocalTime> afterSave = slotStarts(m, masterServiceId, dCustom);
            assertThat(afterSave).as("template starts only (cache evicted)").isNotEmpty()
                    .allSatisfy(start -> assertThat(start).isAfterOrEqualTo(TEMPLATE_FIRST_START));

            ResponseEntity<Void> cancel = restTemplate.exchange(BASE.replace("/masters", "/bookings") + "/" + booking
                            + "/cancel", HttpMethod.PATCH,
                    new HttpEntity<>(Map.of("cancellationReason", "CLIENT_CANCELLED"), auth(client)), Void.class);
            assertThat(cancel.getStatusCode()).as("client cancel").isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(bookingStatus(booking)).isEqualTo("CANCELLED");
            assertThat(slotStarts(m, masterServiceId, dCustom)).as("no slot opens before 14:30 once the booking is gone")
                    .isNotEmpty()
                    .allSatisfy(start -> assertThat(start).isAfterOrEqualTo(TEMPLATE_FIRST_START));
        }

        @Test
        @DisplayName("a booking never makes the save fail or demand consent: no 409, booking row count unchanged")
        void should_answer200WithoutConsent_when_bookingSitsOutsideNewHours() throws Exception {
            SeededMaster m = seedIndependentMaster();
            Actor client = seedUser(Role.CLIENT);
            UUID masterServiceId = createMasterService(m, "Pedicure B581");
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            seedCustomOverride(m.masterId(), m.user(), dCustom, iv(9, 0, 20, 0));
            UUID booking = insertConfirmedBooking(client.userId(), m.masterId(), masterServiceId, dCustom,
                    LocalTime.of(9, 0));

            ResponseEntity<String> response = putChangedTemplate(m.masterId(), m.user(), scheduleId, tplFrom, tplTo);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(bookingStatus(booking)).isEqualTo("CONFIRMED");
            assertThat(bookingRows(m.masterId())).isEqualTo(1L);
            assertThat(extrasSnapshot(m.masterId())).as("no extras written to cover the booking").isEmpty();
            assertThat(overrideDates(m.masterId())).as("no covering override written").isEmpty();
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Rate limit — template saves share the override write bucket (B581 security MEDIUM)
    // ══════════════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("repeated template saves are throttled with 429 + Retry-After once the per-user override-write bucket is spent")
    void should_return429_when_templateSavedMoreOftenThanOverrideWriteCapacity() throws Exception {
        SeededMaster m = seedIndependentMaster();
        UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
        // createTemplate consumed one token of this fresh user's bucket (the fresh user is the bucket key).
        for (long write = 1; write < overrideWriteCapacity; write++) {
            assertThat(putTemplate(m.masterId(), m.user(), scheduleId, tplFrom, tplTo).getStatusCode())
                    .as("write %d is within capacity", write + 1).isEqualTo(HttpStatus.OK);
        }

        ResponseEntity<String> throttled = putTemplate(m.masterId(), m.user(), scheduleId, tplFrom, tplTo);

        assertThat(throttled.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(throttled.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNotNull();
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Concurrency — the per-master advisory lock
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("per-master advisory lock")
    class Locking {

        /**
         * Simulates an override PUT that is mid-flight: its transaction holds the master's advisory lock
         * (salt 0, the one every override/extras/booking write takes) and has inserted an override row inside
         * the template range that is not committed yet.
         */
        private void holdLockWithUncommittedOverride(UUID masterId, LocalDate date, CountDownLatch held,
                                                     CountDownLatch release) throws Exception {
            try (HeldDbLock masterLock = HeldDbLock.masterAdvisoryLock(dataSource, masterId);
                 Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                try (PreparedStatement insert = connection.prepareStatement("INSERT INTO schedule_exceptions "
                        + "(id, master_id, date, kind, created_at, updated_at) VALUES (?, ?, ?, 'DAY_OFF', NOW(), NOW())")) {
                    insert.setObject(1, UUID.randomUUID());
                    insert.setObject(2, masterId);
                    insert.setObject(3, date);
                    insert.executeUpdate();
                }
                held.countDown();
                if (!release.await(30, TimeUnit.SECONDS)) {
                    connection.rollback();
                    throw new IllegalStateException("holder never released");
                }
                connection.commit();
            }
        }

        @Test
        @DisplayName("a template save WAITS for an in-flight override write, then replaces the override it committed")
        void should_serialiseAfterInFlightOverrideWrite_when_templateSaved() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            LocalDate racedDate = tplFrom.plusDays(5);
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch saveDone = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> {
                    try {
                        holdLockWithUncommittedOverride(m.masterId(), racedDate, held, release);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }, pool);
                assertThat(held.await(30, TimeUnit.SECONDS)).as("holder acquired the lock").isTrue();

                CompletableFuture<ResponseEntity<String>> save = CompletableFuture.supplyAsync(() -> {
                    try {
                        return putChangedTemplate(m.masterId(), m.user(), scheduleId, tplFrom, tplTo);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    } finally {
                        saveDone.countDown();
                    }
                }, pool);

                boolean blocked = LockWaiters.awaitBlockedOnLock(jdbcTemplate, "pg_advisory_xact_lock", saveDone,
                        Duration.ofSeconds(2));
                assertThat(blocked).as("the save is parked on the master's advisory lock").isTrue();
                assertThat(save.isDone()).as("save has not returned while the lock is held").isFalse();
                assertThat(overrideDates(m.masterId())).as("uncommitted override invisible").isEmpty();

                release.countDown();
                holder.get(10, TimeUnit.SECONDS);
                ResponseEntity<String> response = save.get(10, TimeUnit.SECONDS);

                assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
                assertThat(overrideDates(m.masterId()))
                        .as("the save ran AFTER the override committed, so it replaced it").isEmpty();
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Authorization — a denied caller deletes nothing
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("authorization matrix")
    class Authorization {

        private record Target(SeededMaster master, Actor manager, UUID scheduleId) {}

        private Target independentTarget() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = createTemplate(m.masterId(), m.user(), tplFrom, tplTo);
            seedProdOverrides(m);
            return new Target(m, m.user(), scheduleId);
        }

        private Target salonMasterTarget(SeededSalon salon) throws Exception {
            SeededMaster m = seedSalonMaster(salon);
            UUID scheduleId = createTemplate(m.masterId(), salon.owner(), tplFrom, tplTo);
            seedCustomOverride(m.masterId(), salon.owner(), dCustom, iv(9, 0, 20, 0));
            seedTimesOverride(m.masterId(), salon.owner(), dTimes, LocalTime.of(9, 0));
            seedDayOffOverride(m.masterId(), salon.owner(), dDayOff);
            return new Target(m, salon.owner(), scheduleId);
        }

        private void assertDeniedAndNothingDeleted(Target target, Actor attacker, HttpStatus expected)
                throws Exception {
            List<UUID> before = overrideIds(target.master().masterId());
            assertThat(before).as("precondition").hasSize(3);

            ResponseEntity<String> put = putTemplate(target.master().masterId(), attacker, target.scheduleId(),
                    tplFrom, tplTo);
            ResponseEntity<String> post = postTemplate(target.master().masterId(), attacker, tplFrom, tplTo);

            assertThat(put.getStatusCode()).as("PUT").isEqualTo(expected);
            assertThat(post.getStatusCode()).as("POST").isEqualTo(expected);
            assertThat(overrideIds(target.master().masterId())).as("denied caller deleted nothing").isEqualTo(before);
        }

        private void assertAllowedAndCleared(Target target, Actor actor) throws Exception {
            ResponseEntity<String> put = putChangedTemplate(target.master().masterId(), actor,
                    target.scheduleId(), tplFrom, tplTo);

            assertThat(put.getStatusCode()).as(put.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(overrideDates(target.master().masterId())).isEmpty();
        }

        @Test
        @DisplayName("INDEPENDENT_MASTER on his own schedule -> 200, overrides replaced")
        void should_replace_when_independentMasterSavesOwnTemplate() throws Exception {
            Target target = independentTarget();

            assertAllowedAndCleared(target, target.master().user());
        }

        @Test
        @DisplayName("another INDEPENDENT_MASTER -> 403 on PUT and POST, nothing deleted")
        void should_answer403_when_otherIndependentMasterSaves() throws Exception {
            Target target = independentTarget();
            SeededMaster attacker = seedIndependentMaster();

            assertDeniedAndNothingDeleted(target, attacker.user(), HttpStatus.FORBIDDEN);
        }

        @Test
        @DisplayName("SALON_OWNER of the master's salon -> 200, overrides replaced")
        void should_replace_when_salonOwnerSaves() throws Exception {
            Target target = salonMasterTarget(seedSalon());

            assertAllowedAndCleared(target, target.manager());
        }

        @Test
        @DisplayName("SALON_ADMIN of the master's salon -> 200, overrides replaced")
        void should_replace_when_salonAdminSaves() throws Exception {
            SeededSalon salon = seedSalon();
            Target target = salonMasterTarget(salon);

            assertAllowedAndCleared(target, salon.admin());
        }

        @Test
        @DisplayName("owner and admin of ANOTHER salon -> 403, nothing deleted")
        void should_answer403_when_otherSalonManagerSaves() throws Exception {
            SeededSalon salon = seedSalon();
            SeededSalon other = seedSalon();
            Target target = salonMasterTarget(salon);

            assertDeniedAndNothingDeleted(target, other.owner(), HttpStatus.FORBIDDEN);
            assertDeniedAndNothingDeleted(target, other.admin(), HttpStatus.FORBIDDEN);
        }

        @Test
        @DisplayName("SALON_MASTER saving his own template -> 403 (read-only calendar), nothing deleted")
        void should_answer403_when_salonMasterSavesOwnTemplate() throws Exception {
            Target target = salonMasterTarget(seedSalon());

            assertDeniedAndNothingDeleted(target, target.master().user(), HttpStatus.FORBIDDEN);
        }

        @Test
        @DisplayName("CLIENT -> 403, nothing deleted")
        void should_answer403_when_clientSaves() throws Exception {
            Target target = independentTarget();

            assertDeniedAndNothingDeleted(target, seedUser(Role.CLIENT), HttpStatus.FORBIDDEN);
        }

        @Test
        @DisplayName("anonymous -> 401, nothing deleted")
        void should_answer401_when_anonymousSaves() throws Exception {
            Target target = independentTarget();

            assertDeniedAndNothingDeleted(target, null, HttpStatus.UNAUTHORIZED);
        }

        @Test
        @DisplayName("PUT on own master path with ANOTHER master's scheduleId -> 404, both masters' overrides unchanged")
        void should_answer404AndDeleteNothing_when_scheduleIdBelongsToOtherMaster() throws Exception {
            Target masterA = independentTarget();
            Target masterB = independentTarget();
            // The window must not overlap A's own template, else the overlap gate (400) answers before the
            // ownership lookup; overrides inside the window prove a wrongly-executed save would delete them.
            LocalDate winFrom = tplTo.plusDays(10);
            LocalDate winTo = tplTo.plusDays(30);
            seedDayOffOverride(masterA.master().masterId(), masterA.manager(), winFrom.plusDays(2));
            seedDayOffOverride(masterB.master().masterId(), masterB.manager(), winFrom.plusDays(2));
            List<UUID> aBefore = overrideIds(masterA.master().masterId());
            List<UUID> bBefore = overrideIds(masterB.master().masterId());
            assertThat(aBefore).as("precondition A").hasSize(4);
            assertThat(bBefore).as("precondition B").hasSize(4);

            ResponseEntity<String> response = putChangedTemplate(masterA.master().masterId(), masterA.manager(),
                    masterB.scheduleId(), winFrom, winTo);

            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(overrideIds(masterA.master().masterId())).as("A's overrides untouched").isEqualTo(aBefore);
            assertThat(overrideIds(masterB.master().masterId())).as("B's overrides untouched").isEqualTo(bBefore);
        }

        @Test
        @DisplayName("a rejected write (validation 400: validTo before validFrom) deletes nothing")
        void should_deleteNothing_when_requestIsInvalid() throws Exception {
            Target target = independentTarget();
            List<UUID> before = overrideIds(target.master().masterId());

            ResponseEntity<String> response = putChangedTemplate(target.master().masterId(), target.manager(),
                    target.scheduleId(), tplTo, tplFrom);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(overrideIds(target.master().masterId())).isEqualTo(before);
        }
    }
}
