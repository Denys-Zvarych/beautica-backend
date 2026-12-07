package com.beautica.booking;

import com.beautica.booking.service.SlotCalculationService;
import com.beautica.common.TimeZones;
import com.beautica.master.timeblock.repository.MasterTimeBlockRepository;
import com.beautica.support.MasterTimeBlockTestFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 611 QA — calendar notes over the public salon link, client create / reschedule, and the Kyiv DST change.
 * A note is private provider data: every refusal must look exactly like a taken slot and no public body may carry it.
 */
@DisplayName("Master calendar notes — salon link, client create/reschedule, no leak, DST (real Postgres)")
class MasterTimeBlockExposureIT extends AbstractStaffBookingIT {

    private static final String SECRET = "Таємний-лікар-611";

    @Autowired
    private SlotCalculationService slotCalculationService;

    @Autowired
    private MasterTimeBlockRepository timeBlockRepository;

    private String salonSlug;

    @BeforeEach
    void giveSalonALink() {
        salonSlug = "qa-" + salon.salonId();
        jdbcTemplate.update("UPDATE salons SET booking_slug = ? WHERE id = ?", salonSlug, salon.salonId());
    }

    private void insertNote(OffsetDateTime from, OffsetDateTime to) {
        new MasterTimeBlockTestFixtures(timeBlockRepository).save(salon.masterId(), from, to, SECRET);
    }

    private static OffsetDateTime kyiv(LocalDate d, LocalTime t) {
        return ZonedDateTime.of(d, t, TimeZones.KYIV).toOffsetDateTime();
    }

    private String clientToken() {
        return tokenFor(insertUser("CLIENT", null).email());
    }

    private ResponseEntity<String> clientCreate(String token, OffsetDateTime startsAt) {
        String body = """
                {"masterId":"%s","masterServiceId":"%s","startsAt":"%s"}
                """.formatted(salon.masterId(), salon.masterServiceId(), startsAt);
        return restTemplate.exchange("/api/v1/bookings", HttpMethod.POST,
                new HttpEntity<>(body, bearerHeaders(token)), String.class);
    }

    private ResponseEntity<String> clientReschedule(String token, String bookingId, OffsetDateTime to) {
        return restTemplate.exchange("/api/v1/bookings/" + bookingId + "/reschedule", HttpMethod.PATCH,
                new HttpEntity<>("{\"newStartsAt\":\"" + to + "\"}", bearerHeaders(token)), String.class);
    }

    private String bookingId(ResponseEntity<String> created) throws Exception {
        assertThat(created.getStatusCode()).as("setup booking, body=%s", created.getBody()).isEqualTo(HttpStatus.CREATED);
        return objectMapper.readTree(created.getBody()).path("data").path("id").asText();
    }

    // ── (b) salon link ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("salon-link availability hides the noted hours, keeps the rest, and never echoes the note text")
    void should_hideNoteFromSalonLinkAvailability_when_noteCoversMidday() throws Exception {
        LocalDate day = LocalDate.now(TimeZones.KYIV).plusDays(3);
        insertNote(kyiv(day, LocalTime.of(11, 0)), kyiv(day, LocalTime.of(13, 0)));

        ResponseEntity<String> resp = restTemplate.getForEntity("/api/v1/book/s/" + salonSlug + "/masters/"
                + salon.masterId() + "/availability?date=" + day + "&serviceId=" + salon.masterServiceId(), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var starts = new java.util.ArrayList<LocalTime>();
        for (JsonNode n : objectMapper.readTree(resp.getBody())) {
            starts.add(ZonedDateTime.parse(n.path("startsAt").asText()).withZoneSameInstant(TimeZones.KYIV).toLocalTime());
        }
        assertThat(starts).contains(LocalTime.of(9, 0), LocalTime.of(13, 0))
                .doesNotContain(LocalTime.of(10, 30), LocalTime.of(11, 0), LocalTime.of(12, 0), LocalTime.of(12, 30));
        assertThat(resp.getBody()).doesNotContain(SECRET);
    }

    @Test
    @DisplayName("salon-link bookable-days marks a fully noted day not working and leaks no note text")
    void should_dropCoveredDayFromSalonBookableDays_when_noteCoversWholeDay() throws Exception {
        LocalDate day = LocalDate.now(TimeZones.KYIV).plusDays(3);
        insertNote(kyiv(day, LocalTime.of(0, 0)), kyiv(day.plusDays(1), LocalTime.of(0, 0)));

        ResponseEntity<String> resp = restTemplate.getForEntity("/api/v1/book/s/" + salonSlug + "/masters/"
                + salon.masterId() + "/bookable-days?from=" + day + "&to=" + day.plusDays(1)
                + "&serviceId=" + salon.masterServiceId(), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode days = objectMapper.readTree(resp.getBody());
        assertThat(days.get(0).path("date").asText()).isEqualTo(day.toString());
        assertThat(days.get(0).path("working").asBoolean()).isFalse();
        assertThat(days.get(1).path("working").asBoolean()).isTrue();
        assertThat(resp.getBody()).doesNotContain(SECRET);
    }

    // ── (c)+(e) client create / reschedule ────────────────────────────────────────

    @Test
    @DisplayName("client create into a note is 409 with the same message as a taken slot; the note text is not leaked")
    void should_return409LikeTakenSlot_when_clientCreatesInsideNote() throws Exception {
        LocalDate day = LocalDate.now(TimeZones.KYIV).plusDays(1);
        insertNote(kyiv(day, LocalTime.of(11, 0)), kyiv(day, LocalTime.of(13, 0)));
        String first = clientToken();
        String second = clientToken();
        assertThat(clientCreate(first, kyiv(day, LocalTime.of(14, 0))).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<String> inNote = clientCreate(second, kyiv(day, LocalTime.NOON));
        ResponseEntity<String> inTaken = clientCreate(second, kyiv(day, LocalTime.of(14, 0)));

        assertThat(inNote.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(inTaken.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(objectMapper.readTree(inNote.getBody()).path("message").asText())
                .isEqualTo(objectMapper.readTree(inTaken.getBody()).path("message").asText());
        assertThat(inNote.getBody()).doesNotContain(SECRET).doesNotContain("time-block");
        assertThat(bookingCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("client reschedule into a note is 409, leaks no note text and leaves the booking where it was")
    void should_return409AndKeepBooking_when_clientReschedulesIntoNote() throws Exception {
        LocalDate day = LocalDate.now(TimeZones.KYIV).plusDays(1);
        String token = clientToken();
        String id = bookingId(clientCreate(token, kyiv(day, LocalTime.of(15, 0))));
        insertNote(kyiv(day, LocalTime.of(11, 0)), kyiv(day, LocalTime.of(13, 0)));

        ResponseEntity<String> resp = clientReschedule(token, id, kyiv(day, LocalTime.NOON));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(resp.getBody()).doesNotContain(SECRET).doesNotContain("time-block");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT to_char(starts_at AT TIME ZONE 'Europe/Kyiv', 'HH24:MI') FROM bookings WHERE id = ?::uuid",
                String.class, id)).isEqualTo("15:00");
    }

    @Test
    @DisplayName("client reschedule to a free hour beside a note still succeeds (the note blocks only its own range)")
    void should_reschedule_when_targetIsBesideNote() throws Exception {
        LocalDate day = LocalDate.now(TimeZones.KYIV).plusDays(1);
        String token = clientToken();
        String id = bookingId(clientCreate(token, kyiv(day, LocalTime.of(15, 0))));
        insertNote(kyiv(day, LocalTime.of(11, 0)), kyiv(day, LocalTime.of(13, 0)));

        ResponseEntity<String> resp = clientReschedule(token, id, kyiv(day, LocalTime.of(13, 0)));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("public guest availability and booking-page info never contain the note text")
    void should_notLeakNote_when_publicMasterLinkRead() {
        LocalDate day = LocalDate.now(TimeZones.KYIV).plusDays(2);
        insertNote(kyiv(day, LocalTime.of(10, 0)), kyiv(day, LocalTime.of(12, 0)));

        ResponseEntity<String> slots = restTemplate.getForEntity("/api/v1/book/" + salon.bookingSlug()
                + "/availability?date=" + day + "&serviceId=" + salon.masterServiceId(), String.class);
        ResponseEntity<String> info = restTemplate.getForEntity("/api/v1/book/" + salon.bookingSlug() + "/info", String.class);
        ResponseEntity<String> salonInfo = restTemplate.getForEntity("/api/v1/book/s/" + salonSlug + "/info", String.class);

        assertThat(slots.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(slots.getBody()).doesNotContain(SECRET);
        assertThat(info.getBody()).doesNotContain(SECRET);
        assertThat(salonInfo.getBody()).doesNotContain(SECRET);
    }

    // ── (d) DST ───────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("a note spanning the Kyiv spring-forward night blocks the 28th entirely and the 29th until 12:00 local")
    void should_blockCorrectLocalHours_when_noteSpansDstChange() {
        LocalDate sat = LocalDate.of(2027, 3, 27);
        LocalDate sun = sat.plusDays(1);
        LocalDate mon = sat.plusDays(2);
        insertNote(kyiv(sat, LocalTime.of(20, 0)), kyiv(mon, LocalTime.NOON));

        var sunSlots = slotCalculationService.getAvailableSlots(salon.masterId(), sun, salon.masterServiceId());
        var monSlots = slotCalculationService.getAvailableSlots(salon.masterId(), mon, salon.masterServiceId());

        assertThat(sunSlots).isEmpty();
        assertThat(monSlots).extracting(s -> s.startsAt().withZoneSameInstant(TimeZones.KYIV).toLocalTime())
                .isNotEmpty().first().isEqualTo(LocalTime.NOON);
    }
}
