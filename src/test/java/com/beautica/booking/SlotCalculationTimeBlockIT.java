package com.beautica.booking;

import com.beautica.booking.dto.AvailableSlotResponse;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.booking.repository.PostLockRescheduleCheck;
import com.beautica.booking.repository.PostLockSlotCheck;
import com.beautica.booking.service.SlotCalculationService;
import com.beautica.common.TimeZones;
import com.beautica.master.dto.MasterWorkingDayResponse;
import com.beautica.master.timeblock.repository.MasterTimeBlockRepository;
import com.beautica.support.MasterTimeBlockTestFixtures;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.repository.MasterServiceRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 611 (SCH-70..73, BOOK-93, GST-106) — a master calendar note is a second source of busy intervals. Drives the
 * real slot service, the public guest endpoints, the batched search/catalogue gate, the staff walk-in create and the
 * post-lock SQL over real Postgres. Notes are inserted by SQL where the subject is the slot path (so a validation rule
 * can never mask a merge bug) and through the HTTP API where the subject is the write path.
 */
@DisplayName("Master calendar notes — slot blocking on every path (real Postgres)")
class SlotCalculationTimeBlockIT extends AbstractStaffBookingIT {

    @Autowired
    private SlotCalculationService slotCalculationService;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private MasterServiceRepository masterServiceRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    // ── fixtures ──────────────────────────────────────────────────────────────────

    private static LocalDate nextMonday() {
        return LocalDate.now(TimeZones.KYIV).plusDays(7).with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
    }

    private static OffsetDateTime kyiv(LocalDate date, LocalTime time) {
        return ZonedDateTime.of(date, time, TimeZones.KYIV).toOffsetDateTime();
    }

    @Autowired
    private MasterTimeBlockRepository timeBlockRepository;

    private void insertBlock(UUID masterId, OffsetDateTime from, OffsetDateTime to) {
        new MasterTimeBlockTestFixtures(timeBlockRepository).save(masterId, from, to);
    }

    /** Mon 10:00 -> Wed 15:00 (the schedule fixture is 09:00-17:00 every day, 60-min service). */
    private LocalDate insertThreeDayBlock(UUID masterId) {
        LocalDate monday = nextMonday();
        insertBlock(masterId, kyiv(monday, LocalTime.of(10, 0)), kyiv(monday.plusDays(2), LocalTime.of(15, 0)));
        return monday;
    }

    private static LocalTime startOf(AvailableSlotResponse slot) {
        return slot.startsAt().withZoneSameInstant(TimeZones.KYIV).toLocalTime();
    }

    private static LocalTime endOf(AvailableSlotResponse slot) {
        return slot.endsAt().withZoneSameInstant(TimeZones.KYIV).toLocalTime();
    }

    private List<ZonedDateTime> guestStarts(String slug, LocalDate date, UUID serviceId) throws Exception {
        ResponseEntity<String> resp = restTemplate.getForEntity(
                "/api/v1/book/" + slug + "/availability?date=" + date + "&serviceId=" + serviceId, String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<ZonedDateTime> starts = new ArrayList<>();
        for (JsonNode n : objectMapper.readTree(resp.getBody())) {
            starts.add(ZonedDateTime.parse(n.path("startsAt").asText()));
        }
        return starts;
    }

    // ── slot paths ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("a 3-day note removes only the overlapping slots from the master slot list")
    void should_removeOnlyOverlappingSlots_when_threeDayNote() {
        LocalDate monday = insertThreeDayBlock(salon.masterId());

        List<AvailableSlotResponse> mon = slotCalculationService.getAvailableSlots(salon.masterId(), monday, salon.masterServiceId());
        List<AvailableSlotResponse> tue = slotCalculationService.getAvailableSlots(salon.masterId(), monday.plusDays(1), salon.masterServiceId());
        List<AvailableSlotResponse> wed = slotCalculationService.getAvailableSlots(salon.masterId(), monday.plusDays(2), salon.masterServiceId());

        assertThat(mon).isNotEmpty().allSatisfy(s -> assertThat(endOf(s)).isBeforeOrEqualTo(LocalTime.of(10, 0)));
        assertThat(mon).extracting(SlotCalculationTimeBlockIT::startOf).contains(LocalTime.of(9, 0));
        assertThat(tue).isEmpty();
        assertThat(wed).isNotEmpty().allSatisfy(s -> assertThat(startOf(s)).isAfterOrEqualTo(LocalTime.of(15, 0)));
    }

    @Test
    @DisplayName("the public guest link offers no slot inside the note and keeps the ones around it")
    void should_hideNoteFromGuestLink_when_noteCoversSlots() throws Exception {
        LocalDate monday = insertThreeDayBlock(salon.masterId());

        List<ZonedDateTime> mon = guestStarts(salon.bookingSlug(), monday, salon.masterServiceId());
        List<ZonedDateTime> tue = guestStarts(salon.bookingSlug(), monday.plusDays(1), salon.masterServiceId());

        assertThat(mon).isNotEmpty().allSatisfy(s ->
                assertThat(s.withZoneSameInstant(TimeZones.KYIV).toLocalTime().plusMinutes(60)).isBeforeOrEqualTo(LocalTime.of(10, 0)));
        assertThat(tue).isEmpty();
    }

    @Test
    @DisplayName("a fully covered Tuesday is not a bookable day; Monday and Wednesday stay bookable")
    void should_dropFullyCoveredDay_when_computingBookableDays() {
        LocalDate monday = insertThreeDayBlock(salon.masterId());

        List<MasterWorkingDayResponse> days = slotCalculationService.getBookableWorkingDays(
                salon.masterId(), monday, monday.plusDays(2), salon.masterServiceId());

        assertThat(days).extracting(MasterWorkingDayResponse::date, MasterWorkingDayResponse::working)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(monday, true),
                        org.assertj.core.groups.Tuple.tuple(monday.plusDays(1), false),
                        org.assertj.core.groups.Tuple.tuple(monday.plusDays(2), true));
    }

    @Test
    @DisplayName("the batched bookability gate drops a master whose whole horizon is covered, keeps a free one")
    void should_dropMasterFromBatchGate_when_noteCoversHorizon() {
        Independent blocked = seedIndependentMaster();
        Independent free = seedIndependentMaster();
        OffsetDateTime from = OffsetDateTime.now().minusHours(2).withMinute(0).withSecond(0).withNano(0);
        OffsetDateTime to = LocalDate.now(TimeZones.KYIV).plusDays(731).atStartOfDay(TimeZones.KYIV).toOffsetDateTime();
        insertBlock(blocked.masterId(), from, to);

        Map<UUID, List<MasterServiceAssignment>> kept = new TransactionTemplate(transactionManager).execute(tx -> {
            MasterServiceAssignment a = masterServiceRepository.findById(blocked.masterServiceId()).orElseThrow();
            MasterServiceAssignment b = masterServiceRepository.findById(free.masterServiceId()).orElseThrow();
            return slotCalculationService.filterBookableAssignmentsBatch(
                    Map.of(blocked.masterId(), List.of(a), free.masterId(), List.of(b)));
        });

        assertThat(kept.getOrDefault(blocked.masterId(), List.of())).isEmpty();
        assertThat(kept.get(free.masterId())).hasSize(1);
    }

    // ── create paths ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("a staff walk-in starting inside a note is refused 409; one outside it succeeds")
    void should_refuseWalkIn_when_startInsideNote() {
        insertBlock(salon.masterId(), tomorrowAt(LocalTime.of(11, 0)), tomorrowAt(LocalTime.of(13, 0)));
        String token = tokenFor(salon.ownerEmail());

        ResponseEntity<String> inside = postWalkInRaw(token, tomorrowAt(LocalTime.NOON));
        Visit outside = postWalkIn(salon.masterId(), List.of(salon.masterServiceId()), token, tomorrowAt(LocalTime.of(14, 0)));

        assertThat(inside.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(outside.bookingIds()).hasSize(1);
        assertThat(bookingCount()).isEqualTo(1);
    }

    private ResponseEntity<String> postWalkInRaw(String token, OffsetDateTime startsAt) {
        String body = """
                {"masterServiceIds":["%s"],"startsAt":"%s",
                 "guest":{"name":"%s","surname":"%s","phone":"%s"}}
                """.formatted(salon.masterServiceId(), startsAt, GUEST_FIRST_NAME, GUEST_LAST_NAME, RAW_PHONE);
        return restTemplate.exchange("/api/v1/masters/" + salon.masterId() + "/bookings", HttpMethod.POST,
                new HttpEntity<>(body, bearerHeaders(token)), String.class);
    }

    @Test
    @DisplayName("post-lock create check treats a note as an overlap (the race where a note lands after the slot read)")
    void should_reportOverlap_when_noteCoversRequestedWindowAfterLock() {
        LocalDate monday = nextMonday();
        insertBlock(salon.masterId(), kyiv(monday, LocalTime.of(10, 0)), kyiv(monday, LocalTime.of(12, 0)));

        PostLockSlotCheck inside = bookingRepository.findPostLockBookabilityAndOverlap(
                salon.masterId(), kyiv(monday, LocalTime.of(11, 0)), kyiv(monday, LocalTime.of(12, 0))).orElseThrow();
        PostLockSlotCheck adjacent = bookingRepository.findPostLockBookabilityAndOverlap(
                salon.masterId(), kyiv(monday, LocalTime.of(12, 0)), kyiv(monday, LocalTime.of(13, 0))).orElseThrow();

        assertThat(inside.getOverlapExists()).isTrue();
        assertThat(adjacent.getOverlapExists()).isFalse();
    }

    @Test
    @DisplayName("post-lock reschedule checks (single booking and whole visit) treat a note as an overlap")
    void should_reportOverlap_when_rescheduleTargetsNote() {
        LocalDate monday = nextMonday();
        insertBlock(salon.masterId(), kyiv(monday, LocalTime.of(10, 0)), kyiv(monday, LocalTime.of(12, 0)));
        UUID bookingId = UUID.randomUUID();

        PostLockRescheduleCheck single = bookingRepository.findPostLockConfirmedAndOverlapExcluding(
                salon.masterId(), kyiv(monday, LocalTime.of(11, 0)), kyiv(monday, LocalTime.of(12, 0)), bookingId);
        PostLockRescheduleCheck visit = bookingRepository.findPostLockAllConfirmedAndOverlapExcludingAppointment(
                salon.masterId(), kyiv(monday, LocalTime.of(11, 0)), kyiv(monday, LocalTime.of(12, 0)),
                UUID.randomUUID(), List.of(bookingId), 1);
        PostLockRescheduleCheck free = bookingRepository.findPostLockConfirmedAndOverlapExcluding(
                salon.masterId(), kyiv(monday, LocalTime.of(13, 0)), kyiv(monday, LocalTime.of(14, 0)), bookingId);

        assertThat(single.getOverlapExists()).isTrue();
        assertThat(visit.getOverlapExists()).isTrue();
        assertThat(free.getOverlapExists()).isFalse();
    }

    // ── write path: conflict with an active booking (SCH-73) ──────────────────────

    @Test
    @DisplayName("a note over an active booking is refused 409 listing the booking; the booking is untouched")
    void should_refuseNote_when_overlappingActiveBooking() throws Exception {
        String token = tokenFor(salon.ownerEmail());
        Visit visit = postWalkIn(salon.masterId(), List.of(salon.masterServiceId()), token, tomorrowAt(LocalTime.NOON));
        String body = """
                {"startsAt":"%s","endsAt":"%s","description":"Відпустка"}
                """.formatted(tomorrowAt(LocalTime.of(11, 0)).toInstant(), tomorrowAt(LocalTime.of(14, 0)).toInstant());

        ResponseEntity<String> resp = restTemplate.exchange("/api/v1/masters/" + salon.masterId() + "/time-blocks",
                HttpMethod.POST, new HttpEntity<>(body, bearerHeaders(token)), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode data = objectMapper.readTree(resp.getBody()).path("data");
        assertThat(data.path("code").asText()).isEqualTo("TIME_BLOCK_BOOKING_CONFLICT");
        assertThat(data.path("conflicts")).hasSize(1);
        assertThat(data.path("conflicts").get(0).path("bookingId").asText()).isEqualTo(visit.booking(0).toString());
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM master_time_blocks", Integer.class)).isZero();
        assertThat(onlyBooking().get("status")).isEqualTo("CONFIRMED");
    }

    @Test
    @DisplayName("a note beside an active booking is created, hides the slot, and deleting it frees the slot again")
    void should_blockThenFreeSlot_when_noteCreatedAndDeleted() throws Exception {
        String token = tokenFor(salon.ownerEmail());
        LocalDate day = LocalDate.now(TimeZones.KYIV).plusDays(3);
        String body = """
                {"startsAt":"%s","endsAt":"%s","description":"Стоматолог"}
                """.formatted(kyiv(day, LocalTime.of(10, 0)).toInstant(), kyiv(day, LocalTime.of(12, 0)).toInstant());

        ResponseEntity<String> created = restTemplate.exchange("/api/v1/masters/" + salon.masterId() + "/time-blocks",
                HttpMethod.POST, new HttpEntity<>(body, bearerHeaders(token)), String.class);

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = objectMapper.readTree(created.getBody()).path("data").path("id").asText();
        assertThat(slotCalculationService.getAvailableSlots(salon.masterId(), day, salon.masterServiceId()))
                .extracting(SlotCalculationTimeBlockIT::startOf)
                .doesNotContain(LocalTime.of(10, 0), LocalTime.of(11, 0));

        ResponseEntity<String> deleted = restTemplate.exchange(
                "/api/v1/masters/" + salon.masterId() + "/time-blocks/" + id,
                HttpMethod.DELETE, new HttpEntity<>(bearerHeaders(token)), String.class);

        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM master_time_blocks", Integer.class)).isZero();
    }

    @Test
    @DisplayName("SCH-72: a note a SALON_ADMIN creates on the owner's own row hides that row's slots")
    void should_hideOwnerRowSlots_when_noteCreatedBySalonAdmin() throws Exception {
        String adminToken = tokenFor(insertUser("SALON_ADMIN", salon.salonId()).email());
        LocalDate day = LocalDate.now(TimeZones.KYIV).plusDays(3);
        String body = """
                {"startsAt":"%s","endsAt":"%s","description":"Адмін"}
                """.formatted(kyiv(day, LocalTime.of(10, 0)).toInstant(), kyiv(day, LocalTime.of(12, 0)).toInstant());

        ResponseEntity<String> created = restTemplate.exchange("/api/v1/masters/" + salon.masterId() + "/time-blocks",
                HttpMethod.POST, new HttpEntity<>(body, bearerHeaders(adminToken)), String.class);

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(slotCalculationService.getAvailableSlots(salon.masterId(), day, salon.masterServiceId()))
                .extracting(SlotCalculationTimeBlockIT::startOf)
                .contains(LocalTime.of(9, 0))
                .doesNotContain(LocalTime.of(10, 0), LocalTime.of(11, 0));
    }
}
