package com.beautica.booking.service;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.booking.dto.CreateBookingRequest;
import com.beautica.booking.dto.CreateStaffBookingRequest;
import com.beautica.booking.dto.GuestClientDto;
import com.beautica.common.TimeZones;
import com.beautica.common.exception.GlobalExceptionHandler;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.dto.ExtraHoursRequest;
import com.beautica.master.dto.ScheduleOverrideRequest;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.ScheduleExceptionKind;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.service.ServiceTestFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B561/B562 — the user flows behind «Додати години», end to end over HTTP (real filter chain, real
 * {@code @PreAuthorize}, real slot calculation, real Postgres): a provider adds hours on a day that is not
 * a working day, the client calendar and {@code /slots} open, and BOTH booking paths — the staff walk-in
 * ({@code POST /masters/{id}/bookings}) and the client ({@code POST /bookings}) — accept a start inside the
 * extras and refuse one outside the merged day (BOOK-12: no booking outside the merged day on any path).
 * Unlike {@code MasterExtraHoursIT}, whose bookings are SQL-seeded, every booking here is created through the
 * real create endpoint, so the stranding gate (SCH-44) and the DAY_OFF wipe (SCH-47) are proven against
 * bookings that the slot guard itself admitted.
 */
@DisplayName("Extra hours booking flows (B561/B562) — add hours, see slots, book (staff + client), remove (real Postgres)")
class ExtraHoursBookingFlowIT extends AbstractIntegrationTest {

    private static final String MASTERS = "/api/v1/masters/";
    private static final int SERVICE_MINUTES = 60;
    /** Far enough ahead that no lead-time floor trims a slot, well inside the 180-day horizon. */
    private static final LocalDate DAY = LocalDate.now(TimeZones.KYIV).plusDays(30);

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private ServiceTestFixtures fixtures;

    @BeforeEach
    void setUp() {
        fixtures = new ServiceTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Fixtures
    // ══════════════════════════════════════════════════════════════════════════════════

    /** An INDEPENDENT_MASTER with one active 60-min service and NO template and NO override. */
    private record Master(UUID masterId, String token, UUID masterServiceId) {}

    private Master independentMasterWithoutSchedule() {
        UUID userId = UUID.randomUUID();
        String email = "xh-flow-" + userId + "@beautica.test";
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, first_name, last_name, "
                + "is_active, email_verified) VALUES (?, ?, 'x', 'INDEPENDENT_MASTER', 'Fn', 'Ln', true, true)",
                userId, email);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, master_type, review_count, is_active, "
                + "created_at, updated_at) VALUES (?, ?, 'INDEPENDENT_MASTER', 0, true, NOW(), NOW())",
                masterId, userId);
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, "
                        + "base_duration_minutes, base_price, buffer_minutes_after, is_active, created_at, updated_at) "
                        + "VALUES (?, 'INDEPENDENT_MASTER', ?, 'Manicure', ?, ?, 500.00, 0, true, NOW(), NOW())",
                serviceDefId, userId, resolveUnusedServiceTypeId("INDEPENDENT_MASTER", userId), SERVICE_MINUTES);
        UUID masterServiceId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, "
                + "updated_at) VALUES (?, ?, ?, true, NOW(), NOW())", masterServiceId, masterId, serviceDefId);
        String token = jwtTokenProvider.generateAccessToken(userId, email, Role.INDEPENDENT_MASTER);
        return new Master(masterId, token, masterServiceId);
    }

    private String newClient() throws Exception {
        return fixtures.createClientAndGetToken("xh-flow-client-" + UUID.randomUUID() + "@beautica.test");
    }

    private static WorkIntervalDto iv(int fromH, int fromM, int toH, int toM) {
        return new WorkIntervalDto(LocalTime.of(fromH, fromM), LocalTime.of(toH, toM));
    }

    private static ZonedDateTime at(int hour, int minute) {
        return ZonedDateTime.of(DAY, LocalTime.of(hour, minute), TimeZones.KYIV);
    }

    // ── HTTP ─────────────────────────────────────────────────────────────────────────

    private ResponseEntity<String> exchange(HttpMethod method, String path, String token, Object body)
            throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        String json = body == null ? null : objectMapper.writeValueAsString(body);
        return restTemplate.exchange(path, method, new HttpEntity<>(json, headers), String.class);
    }

    private void addWindows(Master m, WorkIntervalDto... windows) throws Exception {
        ResponseEntity<String> added = exchange(HttpMethod.POST, MASTERS + m.masterId() + "/extra-hours/" + DAY + "/add",
                m.token(), new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(windows), null));
        assertThat(added.getStatusCode()).as("arrange: /add — %s", added.getBody()).isEqualTo(HttpStatus.OK);
    }

    private void addTimes(Master m, LocalTime... times) throws Exception {
        ResponseEntity<String> added = exchange(HttpMethod.POST, MASTERS + m.masterId() + "/extra-hours/" + DAY + "/add",
                m.token(), new AddExtraHoursRequest(WeekdayMode.EXPLICIT_TIMES, null, List.of(times)));
        assertThat(added.getStatusCode()).as("arrange: /add — %s", added.getBody()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<String> putDayOff(Master m, boolean cancelOverlapping) throws Exception {
        return exchange(HttpMethod.PUT, MASTERS + m.masterId() + "/overrides/" + DAY, m.token(),
                new ScheduleOverrideRequest(DAY, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null,
                        cancelOverlapping));
    }

    private List<LocalTime> slotStarts(Master m, String token) throws Exception {
        ResponseEntity<String> response = exchange(HttpMethod.GET, MASTERS + m.masterId() + "/slots?date=" + DAY
                + "&serviceId=" + m.masterServiceId(), token, null);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode slots = objectMapper.readTree(response.getBody()).path("data").path("slots");
        return StreamSupport.stream(slots.spliterator(), false)
                .map(s -> ZonedDateTime.parse(s.path("startsAt").asText())
                        .withZoneSameInstant(TimeZones.KYIV).toLocalTime())
                .sorted().toList();
    }

    /** {@code /working-days} for DAY..DAY+1; with {@code serviceId} = the strict bookable verdict. */
    private List<Boolean> workingDays(Master m, String token, boolean withService) throws Exception {
        String path = MASTERS + m.masterId() + "/working-days?from=" + DAY + "&to=" + DAY.plusDays(1)
                + (withService ? "&serviceId=" + m.masterServiceId() : "");
        ResponseEntity<String> response = exchange(HttpMethod.GET, path, token, null);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return StreamSupport.stream(objectMapper.readTree(response.getBody()).path("data").spliterator(), false)
                .map(d -> d.path("working").asBoolean()).toList();
    }

    private ResponseEntity<String> staffBook(Master m, ZonedDateTime startsAt) throws Exception {
        return exchange(HttpMethod.POST, MASTERS + m.masterId() + "/bookings", m.token(),
                new CreateStaffBookingRequest(List.of(m.masterServiceId()), startsAt.toOffsetDateTime(),
                        new GuestClientDto("Марія", "Левченко", "050 123 45 67")));
    }

    private ResponseEntity<String> clientBook(Master m, String clientToken, ZonedDateTime startsAt) throws Exception {
        return exchange(HttpMethod.POST, "/api/v1/bookings", clientToken,
                new CreateBookingRequest(m.masterId(), m.masterServiceId(), startsAt, null, null, false));
    }

    private String message(ResponseEntity<String> response) throws Exception {
        return objectMapper.readTree(response.getBody()).path("message").asText();
    }

    private UUID onlyBookingId(Master m) {
        return jdbcTemplate.queryForObject("SELECT id FROM bookings WHERE master_id = ?", UUID.class, m.masterId());
    }

    private String bookingStatus(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, bookingId);
    }

    private long bookingCount(Master m) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM bookings WHERE master_id = ?", Long.class,
                m.masterId());
    }

    private long extrasRows(Master m) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM schedule_extra_hours WHERE master_id = ?",
                Long.class, m.masterId());
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Staff walk-in path
    // ══════════════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("IM adds 10:00–12:00 on a no-schedule day: /slots and /working-days open it, a walk-in at 10:00 "
            + "is created and the overlapping starts disappear")
    void should_openSlotsAndAcceptStaffBooking_when_independentMasterAddsHoursOnANoScheduleDay() throws Exception {
        Master m = independentMasterWithoutSchedule();
        String clientToken = newClient();
        assertThat(slotStarts(m, clientToken)).as("precondition: no schedule, no slots").isEmpty();

        addWindows(m, iv(10, 0, 12, 0));

        assertThat(slotStarts(m, clientToken)).as("60-min grid inside the extra window")
                .containsExactly(LocalTime.of(10, 0), LocalTime.of(10, 30), LocalTime.of(11, 0));
        assertThat(workingDays(m, clientToken, true)).as("strict client calendar: extras day open, next day closed")
                .containsExactly(true, false);
        assertThat(workingDays(m, clientToken, false)).as("plain client calendar").containsExactly(true, false);

        ResponseEntity<String> walkIn = staffBook(m, at(10, 0));

        assertThat(walkIn.getStatusCode()).as(walkIn.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(jdbcTemplate.queryForMap("SELECT status, booking_source FROM bookings WHERE master_id = ?",
                m.masterId())).containsEntry("status", "CONFIRMED").containsEntry("booking_source", "STAFF");
        assertThat(slotStarts(m, clientToken)).as("10:00–11:00 is now occupied").containsExactly(LocalTime.of(11, 0));
    }

    @Test
    @DisplayName("a walk-in outside the merged day (extras 10:00–12:00, start 14:00) is refused 409 (generic conflict "
            + "body) and nothing is stored — there is no staff bypass")
    void should_rejectStaffBooking_when_startIsOutsideTheExtraHours() throws Exception {
        Master m = independentMasterWithoutSchedule();
        addWindows(m, iv(10, 0, 12, 0));

        ResponseEntity<String> walkIn = staffBook(m, at(14, 0));

        assertThat(walkIn.getStatusCode()).as(walkIn.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(message(walkIn)).as("the slot verdict is redacted to the generic 409 body")
                .isEqualTo(GlobalExceptionHandler.GENERIC_CONFLICT_MESSAGE);
        assertThat(bookingCount(m)).isZero();
    }

    @Test
    @DisplayName("a walk-in that would run past the end of the extra window (11:30 start, 60 min, window ends 12:00) "
            + "is refused 409")
    void should_rejectStaffBooking_when_visitDoesNotFitInsideTheExtraWindow() throws Exception {
        Master m = independentMasterWithoutSchedule();
        addWindows(m, iv(10, 0, 12, 0));

        ResponseEntity<String> walkIn = staffBook(m, at(11, 30));

        assertThat(walkIn.getStatusCode()).as(walkIn.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(bookingCount(m)).isZero();
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Client online path («Ці години відкриються й для онлайн-запису клієнтів»)
    // ══════════════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("extras on a DAY_OFF override open the day for clients: the client books 10:00 online (201)")
    void should_acceptClientBooking_when_extraHoursOpenADayOffOverride() throws Exception {
        Master m = independentMasterWithoutSchedule();
        assertThat(putDayOff(m, false).getStatusCode()).as("arrange: day off").isEqualTo(HttpStatus.OK);
        addWindows(m, iv(10, 0, 12, 0));
        String clientToken = newClient();

        ResponseEntity<String> booked = clientBook(m, clientToken, at(10, 0));

        assertThat(booked.getStatusCode()).as(booked.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(bookingStatus(onlyBookingId(m))).isEqualTo("CONFIRMED");
        assertThat(slotStarts(m, clientToken)).containsExactly(LocalTime.of(11, 0));
    }

    @Test
    @DisplayName("a client start outside the extras (09:00, extras 10:00–12:00) is refused 409 and nothing is stored")
    void should_rejectClientBooking_when_startIsOutsideTheExtraHours() throws Exception {
        Master m = independentMasterWithoutSchedule();
        addWindows(m, iv(10, 0, 12, 0));

        ResponseEntity<String> booked = clientBook(m, newClient(), at(9, 0));

        assertThat(booked.getStatusCode()).as(booked.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(bookingCount(m)).isZero();
    }

    @Test
    @DisplayName("declared extra times {10:00, 12:00}: after a client takes 10:00 only 12:00 is offered (SCH-18)")
    void should_hideTheConsumedDeclaredTime_when_aClientBooksAnExplicitExtraTime() throws Exception {
        Master m = independentMasterWithoutSchedule();
        addTimes(m, LocalTime.of(10, 0), LocalTime.of(12, 0));
        String clientToken = newClient();
        assertThat(slotStarts(m, clientToken)).containsExactly(LocalTime.of(10, 0), LocalTime.of(12, 0));

        ResponseEntity<String> booked = clientBook(m, clientToken, at(10, 0));

        assertThat(booked.getStatusCode()).as(booked.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(slotStarts(m, clientToken)).containsExactly(LocalTime.of(12, 0));
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Removing extras that hold a real booking (SCH-44) and the DAY_OFF wipe (SCH-47)
    // ══════════════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("DELETE of extras holding a client-created booking: 409 and nothing changes; with "
            + "cancelOverlapping=true 204, booking DECLINED (PROVIDER_UNAVAILABLE) and the day closes")
    void should_rejectThenDecline_when_extrasHoldingAnHttpCreatedBookingAreDeleted() throws Exception {
        Master m = independentMasterWithoutSchedule();
        addWindows(m, iv(10, 0, 12, 0));
        String clientToken = newClient();
        assertThat(clientBook(m, clientToken, at(10, 0)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID bookingId = onlyBookingId(m);
        String path = MASTERS + m.masterId() + "/extra-hours/" + DAY + "?cancelOverlapping=";

        ResponseEntity<String> rejected = exchange(HttpMethod.DELETE, path + "false", m.token(), null);

        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(bookingStatus(bookingId)).isEqualTo("CONFIRMED");
        assertThat(extrasRows(m)).isEqualTo(1);

        ResponseEntity<String> consented = exchange(HttpMethod.DELETE, path + "true", m.token(), null);

        assertThat(consented.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(jdbcTemplate.queryForMap("SELECT status, cancellation_reason FROM bookings WHERE id = ?", bookingId))
                .containsEntry("status", "DECLINED").containsEntry("cancellation_reason", "PROVIDER_UNAVAILABLE");
        assertThat(extrasRows(m)).isZero();
        assertThat(slotStarts(m, clientToken)).as("no base, no extras -> no slots").isEmpty();
    }

    @Test
    @DisplayName("PUT shrinking extras past a staff-created booking: 409; with cancelOverlapping=true 200 and the "
            + "booking DECLINED; the remaining window still takes bookings")
    void should_rejectThenDecline_when_replaceStrandsAStaffCreatedBooking() throws Exception {
        Master m = independentMasterWithoutSchedule();
        addWindows(m, iv(10, 0, 13, 0));
        assertThat(staffBook(m, at(12, 0)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID bookingId = onlyBookingId(m);
        String path = MASTERS + m.masterId() + "/extra-hours/" + DAY;

        ResponseEntity<String> rejected = exchange(HttpMethod.PUT, path, m.token(),
                new ExtraHoursRequest(WeekdayMode.INTERVAL, List.of(iv(10, 0, 11, 0)), null, false));

        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(bookingStatus(bookingId)).isEqualTo("CONFIRMED");

        ResponseEntity<String> consented = exchange(HttpMethod.PUT, path, m.token(),
                new ExtraHoursRequest(WeekdayMode.INTERVAL, List.of(iv(10, 0, 11, 0)), null, true));

        assertThat(consented.getStatusCode()).as(consented.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(bookingStatus(bookingId)).isEqualTo("DECLINED");
        assertThat(staffBook(m, at(10, 0)).getStatusCode()).as("the kept window is still bookable")
                .isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("a DAY_OFF override wipes the extras: slots and the client calendar close and a walk-in into the "
            + "former extras is refused 409")
    void should_closeTheDay_when_dayOffOverrideWipesTheExtras() throws Exception {
        Master m = independentMasterWithoutSchedule();
        addWindows(m, iv(10, 0, 12, 0));
        String clientToken = newClient();
        assertThat(slotStarts(m, clientToken)).as("precondition").isNotEmpty();

        assertThat(putDayOff(m, false).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(extrasRows(m)).as("D7").isZero();
        assertThat(slotStarts(m, clientToken)).isEmpty();
        assertThat(workingDays(m, clientToken, false)).containsExactly(false, false);
        ResponseEntity<String> walkIn = staffBook(m, at(10, 0));
        assertThat(walkIn.getStatusCode()).as(walkIn.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(bookingCount(m)).isZero();
    }

    @Test
    @DisplayName("a DAY_OFF override over extras holding a client booking: 409 and the extras stay; with "
            + "cancelOverlapping=true the booking is DECLINED and the extras are gone")
    void should_rejectThenDeclineAndWipe_when_dayOffOverlapsABookingInsideExtras() throws Exception {
        Master m = independentMasterWithoutSchedule();
        addWindows(m, iv(10, 0, 12, 0));
        assertThat(clientBook(m, newClient(), at(10, 0)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID bookingId = onlyBookingId(m);

        assertThat(putDayOff(m, false).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(extrasRows(m)).isEqualTo(1);
        assertThat(bookingStatus(bookingId)).isEqualTo("CONFIRMED");

        assertThat(putDayOff(m, true).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(extrasRows(m)).isZero();
        assertThat(bookingStatus(bookingId)).isEqualTo("DECLINED");
    }
}
