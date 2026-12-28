package com.beautica.booking;

import com.beautica.auth.phoneotp.GuestTokenProvider;
import com.beautica.common.TimeZones;
import com.beautica.booking.service.SlotCalculationService;
import com.beautica.notification.sms.SmsService;
import com.beautica.support.BookableMasterSeeder;
import com.beautica.support.ClientIpHeaders;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDate;
import java.time.Duration;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BOOK-11 / BOOK-D15 / GST-14 end to end: ONE two-year booking horizon (730 days, {@code app.booking.max-days-ahead})
 * applies to every create path (guest link, staff walk-in, registered client) and to client reschedule. Real HTTP,
 * real Security chain, real Postgres, real slot pipeline — the unit suites mock the schedule oracle, so only here does
 * a start 700 days out have to survive the genuine schedule-fit + overlap checks.
 *
 * <p>Dates are derived from the live Kyiv "today", not a frozen clock: this hierarchy mints JWTs off the injected Clock
 * while JJWT validates against the system clock, so pinning the Clock would break login
 * (see {@link AbstractStaffBookingIT#tomorrowAtNoon()}). Starts are always 10:00 Kyiv on a whole-day offset: the
 * validator compares INSTANTS ({@code gap.toDays() > 730}) while the slot layer compares DATES, and for a 10:00 start
 * +730 is accepted and +731 rejected whatever the time of day (the slot layer's date check closes +731 even when the
 * instant gap is a few hours short of 731 days). The only way to flake is the Kyiv date rolling over between the test
 * computing its offsets and the server reading its clock, which {@link #notNearKyivMidnight()} rules out by skipping
 * (assumption) inside the last/first two minutes of a Kyiv day.
 */
@DisplayName("Booking horizon 730 days (BOOK-11 / BOOK-D15 / GST-14) — every create path + reschedule, Testcontainers")
class BookingHorizonTwoYearsIT extends AbstractStaffBookingIT {

    private static final int INSIDE_HORIZON_DAYS = 700;
    private static final int OUTSIDE_HORIZON_DAYS = 731;
    private static final String GUEST_PHONE = "+380509998877";
    private static final AtomicInteger IP_SEQ = new AtomicInteger(1);

    @Autowired
    private GuestTokenProvider guestTokenProvider;

    @Autowired
    private SlotCalculationService slotCalculationService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @BeforeEach
    void notNearKyivMidnight() {
        ZonedDateTime now = ZonedDateTime.now(TimeZones.KYIV);
        Duration sinceMidnight = Duration.between(now.toLocalDate().atStartOfDay(TimeZones.KYIV), now);
        Assumptions.assumeTrue(sinceMidnight.compareTo(Duration.ofMinutes(2)) > 0
                        && sinceMidnight.compareTo(Duration.ofHours(24).minusMinutes(2)) < 0,
                "Kyiv date may roll over between computing the offsets and the server reading its clock");
    }

    @MockBean
    private SmsService smsService;

    // ── (a) guest link ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("guest link POST /book/{slug}/booking at today+700 → 201 CONFIRMED and one row at that exact start")
    void should_createGuestBooking_when_startIs700DaysAhead() throws Exception {
        OffsetDateTime startsAt = atTenKyiv(INSIDE_HORIZON_DAYS);

        ResponseEntity<String> resp = postGuestBooking(startsAt);

        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID bookingId = UUID.fromString(objectMapper.readTree(resp.getBody()).path("bookingId").asText());
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, master_id, to_char(starts_at AT TIME ZONE 'Europe/Kyiv', 'YYYY-MM-DD HH24:MI') AS local_start "
                        + "FROM bookings WHERE id = ?", bookingId);
        assertThat(row.get("status")).isEqualTo("CONFIRMED");
        assertThat(row.get("master_id")).isEqualTo(salon.masterId());
        assertThat(row.get("local_start")).isEqualTo(kyivToday().plusDays(INSIDE_HORIZON_DAYS) + " 10:00");
    }

    @Test
    @DisplayName("guest link POST /book/{slug}/booking at today+731 → 400 and nothing is persisted")
    void should_reject400_when_guestStartIs731DaysAhead() throws Exception {
        OffsetDateTime startsAt = atTenKyiv(OUTSIDE_HORIZON_DAYS);

        ResponseEntity<String> resp = postGuestBooking(startsAt);

        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(bookingCount()).as("a rejected guest create leaves no row").isZero();
    }

    // ── (b) staff / master manual create ─────────────────────────────────────────

    @Test
    @DisplayName("owner walk-in POST /masters/{id}/bookings at today+700 → 201, one CONFIRMED row at that start")
    void should_createStaffBooking_when_startIs700DaysAhead() {
        OffsetDateTime startsAt = atTenKyiv(INSIDE_HORIZON_DAYS);

        Visit visit = postWalkIn(salon.masterId(), List.of(salon.masterServiceId()), tokenFor(salon.ownerEmail()), startsAt);

        assertThat(visit.bookingIds()).hasSize(1);
        Map<String, Object> row = onlyBooking();
        assertThat(row.get("id")).isEqualTo(visit.booking(0));
        assertThat(row.get("status")).isEqualTo("CONFIRMED");
        assertThat(((java.sql.Timestamp) row.get("starts_at")).toInstant()).isEqualTo(startsAt.toInstant());
    }

    @Test
    @DisplayName("owner walk-in at today+731 → 400 and nothing is persisted")
    void should_reject400_when_staffStartIs731DaysAhead() {
        OffsetDateTime startsAt = atTenKyiv(OUTSIDE_HORIZON_DAYS);
        String body = """
                {"masterServiceIds":["%s"],"startsAt":"%s",
                 "guest":{"name":"%s","surname":"%s","phone":"%s"}}
                """.formatted(salon.masterServiceId(), startsAt, GUEST_FIRST_NAME, GUEST_LAST_NAME, RAW_PHONE);

        ResponseEntity<String> resp = restTemplate.exchange("/api/v1/masters/" + salon.masterId() + "/bookings",
                HttpMethod.POST, new HttpEntity<>(body, bearerHeaders(tokenFor(salon.ownerEmail()))), String.class);

        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(bookingCount()).isZero();
    }

    // ── (c) registered client create + reschedule ────────────────────────────────

    @Test
    @DisplayName("client POST /bookings at today+700 → 201 CONFIRMED; reschedule to today+731 → 400, booking untouched")
    void should_createClientBookingAt700AndRejectRescheduleTo731() throws Exception {
        String clientToken = tokenFor(insertUser("CLIENT", null).email());
        OffsetDateTime created = atTenKyiv(INSIDE_HORIZON_DAYS);

        UUID bookingId = postClientBooking(clientToken, created);
        ResponseEntity<String> resched = reschedule(clientToken, bookingId, atTenKyiv(OUTSIDE_HORIZON_DAYS));

        assertThat(resched.getStatusCode()).as("body=%s", resched.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> row = jdbcTemplate.queryForMap("SELECT status, starts_at FROM bookings WHERE id = ?", bookingId);
        assertThat(row.get("status")).isEqualTo("CONFIRMED");
        assertThat(((java.sql.Timestamp) row.get("starts_at")).toInstant())
                .as("a rejected reschedule must not move the booking").isEqualTo(created.toInstant());
    }

    @Test
    @DisplayName("client POST /bookings at today+731 → 400, nothing persisted")
    void should_reject400_when_clientStartIs731DaysAhead() throws Exception {
        String clientToken = tokenFor(insertUser("CLIENT", null).email());
        var request = Map.of("masterId", salon.masterId(), "masterServiceId", salon.masterServiceId(),
                "startsAt", atTenKyiv(OUTSIDE_HORIZON_DAYS).toString());

        ResponseEntity<String> resp = restTemplate.exchange("/api/v1/bookings", HttpMethod.POST,
                new HttpEntity<>(request, bearerHeaders(clientToken)), String.class);

        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(bookingCount()).isZero();
    }

    @Test
    @DisplayName("client reschedule from today+3 to today+700 → 200 and the booking moves there (positive twin of the 731 reject)")
    void should_rescheduleClientBooking_when_newStartIs700DaysAhead() throws Exception {
        String clientToken = tokenFor(insertUser("CLIENT", null).email());
        UUID bookingId = postClientBooking(clientToken, atTenKyiv(3));
        OffsetDateTime target = atTenKyiv(INSIDE_HORIZON_DAYS);

        ResponseEntity<String> resched = reschedule(clientToken, bookingId, target);

        assertThat(resched.getStatusCode()).as("body=%s", resched.getBody()).isEqualTo(HttpStatus.OK);
        var startsAt = jdbcTemplate.queryForObject("SELECT starts_at FROM bookings WHERE id = ?",
                java.sql.Timestamp.class, bookingId);
        assertThat(startsAt.toInstant()).isEqualTo(target.toInstant());
    }

    // ── exact boundary: +730 accepted, +731 rejected (client path, plus both reschedules) ──────────

    @Test
    @DisplayName("client POST /bookings at EXACTLY today+730 → 201 CONFIRMED (the last accepted day; +731 is the 400 above)")
    void should_createClientBooking_when_startIsExactly730DaysAhead() throws Exception {
        String clientToken = tokenFor(insertUser("CLIENT", null).email());
        OffsetDateTime startsAt = atTenKyiv(730);

        UUID bookingId = postClientBooking(clientToken, startsAt);

        var row = jdbcTemplate.queryForObject("SELECT starts_at FROM bookings WHERE id = ?", java.sql.Timestamp.class, bookingId);
        assertThat(row.toInstant()).isEqualTo(startsAt.toInstant());
    }

    @Test
    @DisplayName("client reschedule to EXACTLY today+730 → 200 and the booking moves")
    void should_rescheduleClientBooking_when_newStartIsExactly730DaysAhead() throws Exception {
        String clientToken = tokenFor(insertUser("CLIENT", null).email());
        UUID bookingId = postClientBooking(clientToken, atTenKyiv(3));
        OffsetDateTime target = atTenKyiv(730);

        ResponseEntity<String> resched = reschedule(clientToken, bookingId, target);

        assertThat(resched.getStatusCode()).as("body=%s", resched.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(startsAtOf(bookingId).toInstant()).isEqualTo(target.toInstant());
    }

    // ── (6) provider reschedules ────────────────────────────────────────────────

    @Test
    @DisplayName("provider PATCH /bookings/{id}/reschedule to today+731 → 400, booking untouched; to today+730 → 200")
    void should_rejectProviderRescheduleAt731AndAcceptAt730() throws Exception {
        String clientToken = tokenFor(insertUser("CLIENT", null).email());
        OffsetDateTime original = atTenKyiv(3);
        UUID bookingId = postClientBooking(clientToken, original);
        String ownerToken = tokenFor(salon.ownerEmail());

        ResponseEntity<String> rejected = reschedule(ownerToken, bookingId, atTenKyiv(OUTSIDE_HORIZON_DAYS));
        java.sql.Timestamp afterReject = startsAtOf(bookingId);
        ResponseEntity<String> accepted = reschedule(ownerToken, bookingId, atTenKyiv(730));

        assertThat(rejected.getStatusCode()).as("body=%s", rejected.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(afterReject.toInstant()).as("rejected provider reschedule must not move the booking")
                .isEqualTo(original.toInstant());
        assertThat(accepted.getStatusCode()).as("body=%s", accepted.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(startsAtOf(bookingId).toInstant()).isEqualTo(atTenKyiv(730).toInstant());
    }

    @Test
    @DisplayName("PATCH /appointments/{id}/services/{bookingId}/reschedule to today+731 → 400, row untouched; to today+730 → 200")
    void should_rejectAppointmentItemRescheduleAt731AndAcceptAt730() {
        OffsetDateTime original = atTenKyiv(3);
        String ownerToken = tokenFor(salon.ownerEmail());
        Visit visit = postWalkIn(salon.masterId(), List.of(salon.masterServiceId()), ownerToken, original);
        String url = "/api/v1/appointments/" + visit.appointmentId() + "/services/" + visit.booking(0) + "/reschedule";

        ResponseEntity<String> rejected = restTemplate.exchange(url, HttpMethod.PATCH, new HttpEntity<>(
                Map.of("newStartsAt", atTenKyiv(OUTSIDE_HORIZON_DAYS).toString()), bearerHeaders(ownerToken)), String.class);
        java.sql.Timestamp afterReject = startsAtOf(visit.booking(0));
        ResponseEntity<String> accepted = restTemplate.exchange(url, HttpMethod.PATCH, new HttpEntity<>(
                Map.of("newStartsAt", atTenKyiv(730).toString()), bearerHeaders(ownerToken)), String.class);

        assertThat(rejected.getStatusCode()).as("body=%s", rejected.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(afterReject.toInstant()).as("rejected item reschedule must not move the row")
                .isEqualTo(original.toInstant());
        assertThat(accepted.getStatusCode()).as("body=%s", accepted.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(startsAtOf(visit.booking(0)).toInstant()).isEqualTo(atTenKyiv(730).toInstant());
    }

    // ── (5) guest SALON link /book/s/{slug}/masters/{masterId}/booking ────────────

    @Test
    @DisplayName("guest SALON link at today+700 → 201 CONFIRMED in that salon; at today+731 → 400 and nothing persisted")
    void should_acceptSalonLinkAt700AndRejectAt731() throws Exception {
        String salonSlug = "hz-" + salon.salonId().toString().substring(0, 8) + "-b1";
        jdbcTemplate.update("UPDATE salons SET booking_slug = ? WHERE id = ?", salonSlug, salon.salonId());

        ResponseEntity<String> rejected = postSalonGuestBooking(salonSlug, atTenKyiv(OUTSIDE_HORIZON_DAYS));
        int rowsAfterReject = bookingCount();
        ResponseEntity<String> accepted = postSalonGuestBooking(salonSlug, atTenKyiv(INSIDE_HORIZON_DAYS));

        assertThat(rejected.getStatusCode()).as("body=%s", rejected.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rowsAfterReject).isZero();
        assertThat(accepted.getStatusCode()).as("body=%s", accepted.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> row = onlyBooking();
        assertThat(row.get("status")).isEqualTo("CONFIRMED");
        assertThat(row.get("salon_id")).isEqualTo(salon.salonId());
        assertThat(((java.sql.Timestamp) row.get("starts_at")).toInstant()).isEqualTo(atTenKyiv(INSIDE_HORIZON_DAYS).toInstant());
    }

    // ── (3)/(4) hasBookableFutureSlot over a real DB: chunk walk, no-schedule skip, firstScheduledIndex ────────

    @Test
    @DisplayName("only free slot on day 45 (past the first 31-day chunk) → bookable")
    void should_reportBookable_when_onlyFreeSlotIsDay45() {
        Independent solo = scheduledOnly(45);

        assertThat(bookable(solo)).isTrue();
    }

    @Test
    @DisplayName("only free slot on day 200 → bookable (the walk reaches far past the first chunks)")
    void should_reportBookable_when_onlyFreeSlotIsDay200() {
        Independent solo = scheduledOnly(200);

        assertThat(bookable(solo)).isTrue();
    }

    @Test
    @DisplayName("day 45's only slot is taken, day 200 is free → bookable: the doubling chunk load skips a full day and keeps walking")
    void should_reportBookable_when_day45IsFullyBookedAndDay200IsFree() {
        Independent solo = scheduledOnly(45, 200);
        fillOnlySlotOfDay45(solo);

        assertThat(bookable(solo)).isTrue();
    }

    @Test
    @DisplayName("day 45's only slot is taken and nothing else is scheduled → NOT bookable (the booking load is honoured)")
    void should_reportNotBookable_when_theOnlyScheduledSlotIsBooked() {
        Independent solo = scheduledOnly(45);
        fillOnlySlotOfDay45(solo);

        assertThat(bookable(solo)).isFalse();
    }

    @Test
    @DisplayName("master with NO schedule at all → NOT bookable (skipped, no free slot invented)")
    void should_reportNotBookable_when_masterHasNoSchedule() {
        Independent solo = seedIndependentMaster();
        BookableMasterSeeder.removeSchedule(jdbcTemplate, solo.masterId());

        assertThat(bookable(solo)).isFalse();
    }

    @Test
    @DisplayName("open-ended schedule whose valid_from is day 90 (first 90 days unscheduled) → bookable via firstScheduledIndex")
    void should_reportBookable_when_scheduleValidFromIsDay90() {
        Independent solo = seedIndependentMaster();
        BookableMasterSeeder.removeSchedule(jdbcTemplate, solo.masterId());
        BookableMasterSeeder.seedWeeklyTemplate(jdbcTemplate, solo.masterId(), kyivToday().plusDays(90), null, true);

        assertThat(bookable(solo)).isTrue();
    }

    @Test
    @DisplayName("schedule that ends before today+90 and another that starts at day 90 are both honoured: a gap of unscheduled days is walked, not mistaken for 'no slots'")
    void should_reportBookable_when_scheduleHasLeadingAndMiddleGap() {
        Independent solo = seedIndependentMaster();
        BookableMasterSeeder.removeSchedule(jdbcTemplate, solo.masterId());
        LocalDate today = kyivToday();
        BookableMasterSeeder.seedWeeklyTemplate(jdbcTemplate, solo.masterId(), today.plusDays(10), today.plusDays(20), false);
        BookableMasterSeeder.seedWeeklyTemplate(jdbcTemplate, solo.masterId(), today.plusDays(90), null, true);

        assertThat(bookable(solo)).isTrue();
    }

    // ── helpers (hasBookableFutureSlot) ───────────────────────────────────────────

    private boolean bookable(Independent solo) {
        LocalDate today = kyivToday();
        return slotCalculationService.hasBookableFutureSlot(
                solo.masterId(), solo.masterServiceId(), null, today, today.plusDays(INSIDE_HORIZON_DAYS + 30));
    }

    /** A master whose ONLY working days are the given day offsets: 09:00–17:00, one single-date template each. */
    private Independent scheduledOnly(int... dayOffsets) {
        Independent solo = seedIndependentMaster();
        BookableMasterSeeder.removeSchedule(jdbcTemplate, solo.masterId());
        PublicBookingPageFixtures pages = new PublicBookingPageFixtures(jdbcTemplate, restTemplate, objectMapper, passwordEncoder);
        for (int offset : dayOffsets) {
            LocalDate day = kyivToday().plusDays(offset);
            UUID template = BookableMasterSeeder.seedWeeklyTemplate(jdbcTemplate, solo.masterId(), day, day, false);
            pages.addInterval(template, day, LocalTime.of(9, 0), offset == 45 ? LocalTime.of(10, 0) : LocalTime.of(17, 0));
        }
        return solo;
    }

    /** Day 45 has exactly the 09:00–10:00 hour (see {@link #scheduledOnly}); a 60-minute walk-in takes all of it. */
    private void fillOnlySlotOfDay45(Independent solo) {
        postWalkIn(solo.masterId(), List.of(solo.masterServiceId()), tokenFor(solo.email()), atKyiv(45, LocalTime.of(9, 0)));
    }

    private java.sql.Timestamp startsAtOf(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT starts_at FROM bookings WHERE id = ?", java.sql.Timestamp.class, bookingId);
    }

    private ResponseEntity<String> postSalonGuestBooking(String salonSlug, OffsetDateTime startsAt) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("masterServiceIds", List.of(salon.masterServiceId().toString()));
        body.put("startsAt", startsAt.toString());
        body.put("name", GUEST_FIRST_NAME);
        body.put("surname", GUEST_LAST_NAME);
        body.put("privacyAccepted", true);
        body.put("privacyPolicyVersion", "2026-10-20");
        HttpHeaders headers = bearerHeaders(guestTokenProvider.generate(GUEST_PHONE));
        ClientIpHeaders.set(headers, "203.0.113." + (100 + IP_SEQ.getAndIncrement() % 100));
        return restTemplate.exchange("/api/v1/book/s/" + salonSlug + "/masters/" + salon.masterId() + "/booking",
                HttpMethod.POST, new HttpEntity<>(objectMapper.writeValueAsString(body), headers), String.class);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    private LocalDate kyivToday() {
        return LocalDate.now(TimeZones.KYIV);
    }

    /** 10:00 Kyiv on today + {@code days}: inside the seeded 09:00–17:00 window, on the 30-minute grid. */
    private OffsetDateTime atTenKyiv(int days) {
        return atKyiv(days, LocalTime.of(10, 0));
    }

    private OffsetDateTime atKyiv(int days, LocalTime time) {
        return ZonedDateTime.of(kyivToday().plusDays(days), time, TimeZones.KYIV).toOffsetDateTime();
    }

    private ResponseEntity<String> postGuestBooking(OffsetDateTime startsAt) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serviceId", salon.masterServiceId());
        body.put("startsAt", startsAt.toString());
        body.put("name", GUEST_FIRST_NAME);
        body.put("surname", GUEST_LAST_NAME);
        body.put("privacyAccepted", true);
        body.put("privacyPolicyVersion", "2026-10-20");
        HttpHeaders headers = bearerHeaders(guestTokenProvider.generate(GUEST_PHONE));
        // Own per-IP bucket per call (RFC 5737 TEST-NET-3): the guest-booking cap is per IP and shared across the context.
        ClientIpHeaders.set(headers, "203.0.113." + (100 + IP_SEQ.getAndIncrement() % 100));
        return restTemplate.exchange("/api/v1/book/" + salon.bookingSlug() + "/booking", HttpMethod.POST,
                new HttpEntity<>(objectMapper.writeValueAsString(body), headers), String.class);
    }

    private UUID postClientBooking(String clientToken, OffsetDateTime startsAt) throws Exception {
        var request = Map.of("masterId", salon.masterId(), "masterServiceId", salon.masterServiceId(),
                "startsAt", startsAt.toString());
        ResponseEntity<String> resp = restTemplate.exchange("/api/v1/bookings", HttpMethod.POST,
                new HttpEntity<>(request, bearerHeaders(clientToken)), String.class);
        assertThat(resp.getStatusCode()).as("client create setup, body=%s", resp.getBody()).isEqualTo(HttpStatus.CREATED);
        JsonNode data = objectMapper.readTree(resp.getBody()).path("data");
        assertThat(data.path("status").asText()).isEqualTo("CONFIRMED");
        return UUID.fromString(data.path("id").asText());
    }

    private ResponseEntity<String> reschedule(String clientToken, UUID bookingId, OffsetDateTime newStartsAt) {
        HttpHeaders headers = bearerHeaders(clientToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.exchange("/api/v1/bookings/" + bookingId + "/reschedule", HttpMethod.PATCH,
                new HttpEntity<>(Map.of("newStartsAt", newStartsAt.toString()), headers), String.class);
    }
}
