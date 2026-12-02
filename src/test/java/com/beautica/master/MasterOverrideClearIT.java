package com.beautica.master;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.common.TimeZones;
import com.beautica.common.cache.MasterCachePrefixEvictor;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.dto.ScheduleOverrideRequest;
import com.beautica.master.dto.WeeklyScheduleDayRequest;
import com.beautica.master.dto.WeeklyScheduleRequest;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.entity.ScheduleExceptionKind;
import com.beautica.master.entity.WeekdayMode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * B580 / SCH-51 — {@code DELETE /masters/{id}/overrides/{date}?cancelOverlapping=} and the
 * {@code kind = CLEAR} preview through the FULL HTTP stack (real filter chain, real {@code @PreAuthorize},
 * real Postgres, real conflict service).
 *
 * <p><b>Seeding.</b> Templates, overrides and extras go through the real HTTP APIs. Raw SQL is used ONLY for
 * what the product cannot produce at a deterministic instant: users, masters, salons, service definitions /
 * master services, and CONFIRMED bookings at an exact {@code [startsAt, endsAt)} window in the future (the
 * booking engine would otherwise fight the very working-hours the scenario needs to be inconsistent with —
 * that inconsistency IS the orphan being tested). Same house pattern as {@link MasterScheduleOverrideConflictIT}.
 *
 * <p>Every test seeds its own masters and actors (random ids), so no write-bucket or row is shared. No test
 * relies on DELETE being unthrottled: each test issues only a handful of DELETEs per actor, except the 429
 * test, which deliberately sends 51 DELETEs (capacity 50 + 1) on its own freshly seeded master and actor.
 */
@DisplayName("B580 — override reset (DELETE overrides/{date}) through the conflict gate (SCH-51)")
class MasterOverrideClearIT extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/masters";
    private static final LocalDate FUTURE_DATE = LocalDate.now(TimeZones.KYIV).plusDays(30);
    /** What GlobalExceptionHandler returns for every redacted 409 (same constant the PUT IT asserts). */
    private static final String CONFLICT_MESSAGE = "Request could not be completed due to a conflict";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoSpyBean
    private MasterCachePrefixEvictor cachePrefixEvictor;

    @Autowired
    private CacheManager slotCacheManager;

    // ══════════════════════════════════════════════════════════════════════════════════
    // Fixtures
    // ══════════════════════════════════════════════════════════════════════════════════

    private record Actor(UUID userId, String email, Role role) {}

    private record SeededMaster(UUID masterId, Actor user) {}

    private record SeededSalon(UUID salonId, Actor owner, Actor admin) {}

    private Actor seedUser(Role role) {
        UUID userId = UUID.randomUUID();
        String email = role.name().toLowerCase() + "-clr-" + userId + "@beautica.test";
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, first_name, last_name, "
                        + "is_active, email_verified) VALUES (?, ?, 'x', ?, 'Fn', 'Ln', true, true)",
                userId, email, role.name());
        return new Actor(userId, email, role);
    }

    private SeededMaster seedIndependentMaster() {
        Actor user = seedUser(Role.INDEPENDENT_MASTER);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, master_type, review_count, is_active, "
                + "created_at, updated_at) VALUES (?, ?, 'INDEPENDENT_MASTER', 0, true, NOW(), NOW())",
                masterId, user.userId());
        return new SeededMaster(masterId, user);
    }

    private SeededSalon seedSalon() {
        Actor owner = seedUser(Role.SALON_OWNER);
        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO salons (id, owner_id, name, is_active, created_at, updated_at, city_id) "
                        + "VALUES (?, ?, ?, true, NOW(), NOW(), ?)",
                salonId, owner.userId(), "CLR salon " + salonId, testCityId());
        UUID adminId = UUID.randomUUID();
        String adminEmail = "salonadmin-clr-" + adminId + "@beautica.test";
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, salon_id, first_name, last_name, "
                + "is_active, email_verified) VALUES (?, ?, 'x', 'SALON_ADMIN', ?, 'Fn', 'Ln', true, true)",
                adminId, adminEmail, salonId);
        return new SeededSalon(salonId, owner, new Actor(adminId, adminEmail, Role.SALON_ADMIN));
    }

    private SeededMaster seedSalonMaster(SeededSalon salon) {
        Actor masterUser = seedUser(Role.SALON_MASTER);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, review_count, is_active, "
                + "created_at, updated_at) VALUES (?, ?, ?, 'SALON_MASTER', 0, true, NOW(), NOW())",
                masterId, masterUser.userId(), salon.salonId());
        return new SeededMaster(masterId, masterUser);
    }

    private UUID createMasterService(SeededMaster master, String serviceName) {
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, "
                        + "base_duration_minutes, base_price, buffer_minutes_after, is_active, created_at, updated_at) "
                        + "VALUES (?, 'INDEPENDENT_MASTER', ?, ?, ?, 60, 500.00, 0, true, NOW(), NOW())",
                serviceDefId, master.user().userId(), serviceName,
                resolveUnusedServiceTypeId("INDEPENDENT_MASTER", master.user().userId()));
        UUID masterServiceId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, "
                + "updated_at) VALUES (?, ?, ?, true, NOW(), NOW())", masterServiceId, master.masterId(), serviceDefId);
        return masterServiceId;
    }

    private UUID insertConfirmedBooking(SeededMaster master, LocalTime start, LocalTime end) {
        Actor client = seedUser(Role.CLIENT);
        UUID bookingId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, status, "
                        + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                        + "buffer_minutes_at_booking, booking_source, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'CONFIRMED', ?, ?, 500.00, 60, 0, 'APP', NOW(), NOW())",
                bookingId, client.userId(), master.masterId(), createMasterService(master, "Manicure"),
                kyiv(start), kyiv(end));
        return bookingId;
    }

    private static OffsetDateTime kyiv(LocalTime time) {
        return FUTURE_DATE.atTime(time).atZone(TimeZones.KYIV).toOffsetDateTime();
    }

    private static WorkIntervalDto iv(int fromH, int fromM, int toH, int toM) {
        return new WorkIntervalDto(LocalTime.of(fromH, fromM), LocalTime.of(toH, toM));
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

    /** Seeds the weekly template for FUTURE_DATE's weekday, valid from FUTURE_DATE, via the real API. */
    private void postTemplate(SeededMaster master, WorkIntervalDto... intervals) throws Exception {
        ResponseEntity<String> response = exchange(HttpMethod.POST, "/" + master.masterId() + "/weekly-schedules",
                master.user(), new WeeklyScheduleRequest(FUTURE_DATE, null, List.of(new WeeklyScheduleDayRequest(
                        FUTURE_DATE.getDayOfWeek().getValue(), List.of(intervals)))));
        assertThat(response.getStatusCode()).as("template seed — body: %s", response.getBody())
                .isEqualTo(HttpStatus.CREATED);
    }

    /** Seeds a CUSTOM_HOURS override on FUTURE_DATE via the real API (no booking exists yet, so no gate). */
    private void putOverride(UUID masterId, Actor actor, WorkIntervalDto... intervals) throws Exception {
        ResponseEntity<String> response = exchange(HttpMethod.PUT, "/" + masterId + "/overrides/" + FUTURE_DATE,
                actor, new ScheduleOverrideRequest(FUTURE_DATE, ScheduleExceptionKind.CUSTOM_HOURS,
                        WeekdayMode.INTERVAL, List.of(intervals), null, false));
        assertThat(response.getStatusCode()).as("override seed — body: %s", response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    private void addExtras(SeededMaster master, WorkIntervalDto... windows) throws Exception {
        ResponseEntity<String> response = exchange(HttpMethod.POST,
                "/" + master.masterId() + "/extra-hours/" + FUTURE_DATE + "/add", master.user(),
                new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(windows), null));
        assertThat(response.getStatusCode()).as("extras seed — body: %s", response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<String> deleteOverride(UUID masterId, Actor actor, LocalDate date, String query)
            throws Exception {
        return exchange(HttpMethod.DELETE, "/" + masterId + "/overrides/" + date + query, actor, null);
    }

    private ResponseEntity<String> previewClear(UUID masterId, Actor actor, LocalDate from, LocalDate to)
            throws Exception {
        return exchange(HttpMethod.POST, "/" + masterId + "/overrides/conflicts", actor,
                Map.of("from", from.toString(), "to", to.toString(), "kind", "CLEAR"));
    }

    /** The scenario seeded for the 409 / decline tests: override 09-20 over template 14:30-21, booking 10:00. */
    private record Stranded(SeededMaster master, UUID bookingId) {}

    private Stranded masterWithBookingOutsideTemplate() throws Exception {
        SeededMaster master = seedIndependentMaster();
        postTemplate(master, iv(14, 30, 21, 0));
        putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));
        UUID bookingId = insertConfirmedBooking(master, LocalTime.of(10, 0), LocalTime.of(11, 0));
        return new Stranded(master, bookingId);
    }

    private long overrideRows(UUID masterId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM schedule_exceptions WHERE master_id = ?", Long.class, masterId);
    }

    private String bookingStatus(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, bookingId);
    }

    private long statusChangedRows(UUID bookingId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM notification_outbox WHERE event_type = 'STATUS_CHANGED' AND aggregate_id = ?",
                Long.class, bookingId);
    }

    private UUID insertConfirmedBookingOn(SeededMaster master, LocalDate date, LocalTime start, LocalTime end) {
        UUID bookingId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, status, "
                        + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                        + "buffer_minutes_at_booking, booking_source, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'CONFIRMED', ?, ?, 500.00, 60, 0, 'APP', NOW(), NOW())",
                bookingId, seedUser(Role.CLIENT).userId(), master.masterId(), createMasterService(master, "Manicure"),
                date.atTime(start).atZone(TimeZones.KYIV).toOffsetDateTime(),
                date.atTime(end).atZone(TimeZones.KYIV).toOffsetDateTime());
        return bookingId;
    }

    private UUID insertConfirmedGuestBooking(SeededMaster master, LocalTime start, LocalTime end) {
        UUID bookingId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO bookings (id, master_id, master_service_id, status, starts_at, ends_at, "
                        + "price_at_booking, duration_minutes_at_booking, buffer_minutes_at_booking, "
                        + "booking_source, guest_name, guest_surname, guest_phone, cancel_token, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'CONFIRMED', ?, ?, 500.00, 60, 0, 'LINK', 'Ihor', 'Petrenko', "
                        + "'+380501112233', ?, NOW(), NOW())",
                bookingId, master.masterId(), createMasterService(master, "Guest service"),
                kyiv(start), kyiv(end), UUID.randomUUID());
        return bookingId;
    }

    /** CONFIRMED appointment header + {@code itemCount} contiguous one-hour children from FUTURE_DATE 09:00. */
    private UUID seedAppointmentVisit(SeededMaster master, int itemCount) {
        UUID clientId = seedUser(Role.CLIENT).userId();
        UUID appointmentId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO appointments (id, client_id, salon_id, status, booking_source, created_at, "
                + "updated_at) VALUES (?, ?, NULL, 'CONFIRMED', 'APP', NOW(), NOW())", appointmentId, clientId);
        OffsetDateTime cursor = kyiv(LocalTime.of(9, 0));
        for (int i = 0; i < itemCount; i++) {
            jdbcTemplate.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, status, "
                            + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                            + "buffer_minutes_at_booking, booking_source, appointment_id, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, 'CONFIRMED', ?, ?, 500.00, 60, 0, 'APP', ?, NOW(), NOW())",
                    UUID.randomUUID(), clientId, master.masterId(), createMasterService(master, "Visit item " + i),
                    cursor, cursor.plusHours(1), appointmentId);
            cursor = cursor.plusHours(1);
        }
        return appointmentId;
    }

    private List<String> childStatuses(UUID appointmentId) {
        return jdbcTemplate.queryForList(
                "SELECT status FROM bookings WHERE appointment_id = ? ORDER BY starts_at", String.class, appointmentId);
    }

    private String appointmentStatus(UUID appointmentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM appointments WHERE id = ?", String.class, appointmentId);
    }

    private void putOverrideOn(SeededMaster master, LocalDate date, WorkIntervalDto interval) throws Exception {
        ResponseEntity<String> response = exchange(HttpMethod.PUT, "/" + master.masterId() + "/overrides/" + date,
                master.user(), new ScheduleOverrideRequest(date, ScheduleExceptionKind.CUSTOM_HOURS,
                        WeekdayMode.INTERVAL, List.of(interval), null, false));
        assertThat(response.getStatusCode()).as("override seed — body: %s", response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    /** The weekly template for EVERY weekday, valid from FUTURE_DATE, via the real API. */
    private void postTemplateAllDays(SeededMaster master, WorkIntervalDto interval) throws Exception {
        List<WeeklyScheduleDayRequest> days = java.util.stream.IntStream.rangeClosed(1, 7)
                .mapToObj(d -> new WeeklyScheduleDayRequest(d, List.of(interval))).toList();
        ResponseEntity<String> response = exchange(HttpMethod.POST, "/" + master.masterId() + "/weekly-schedules",
                master.user(), new WeeklyScheduleRequest(FUTURE_DATE, null, days));
        assertThat(response.getStatusCode()).as("template seed — body: %s", response.getBody())
                .isEqualTo(HttpStatus.CREATED);
    }

    private JsonNode slotsOf(SeededMaster master, UUID masterServiceId, Actor client) throws Exception {
        ResponseEntity<String> response = restTemplate.exchange(
                BASE + "/" + master.masterId() + "/slots?date=" + FUTURE_DATE + "&serviceId=" + masterServiceId,
                HttpMethod.GET, new HttpEntity<>(null, auth(client)), String.class);
        assertThat(response.getStatusCode()).as("slots body: %s", response.getBody()).isEqualTo(HttpStatus.OK);
        return data(response).path("slots");
    }

    private boolean slotsCacheHoldsEntryFor(UUID masterId) {
        var nativeCache = (com.github.benmanes.caffeine.cache.Cache<?, ?>)
                slotCacheManager.getCache("available-slots").getNativeCache();
        return nativeCache.asMap().keySet().stream().anyMatch(k -> k.toString().contains(masterId.toString()));
    }

    private static boolean hasSlotStartingAt(JsonNode slots, LocalTime time) {
        for (JsonNode slot : slots) {
            if (java.time.ZonedDateTime.parse(slot.path("startsAt").asText())
                    .withZoneSameInstant(TimeZones.KYIV).toLocalTime().equals(time)) {
                return true;
            }
        }
        return false;
    }

    private JsonNode data(ResponseEntity<String> response) throws Exception {
        return objectMapper.readTree(response.getBody()).path("data");
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Authorization matrix — DELETE overrides/{date}
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("authorization matrix")
    class Authorization {

        @Test
        @DisplayName("INDEPENDENT_MASTER resetting their OWN override -> 204, override row removed")
        void should_return204AndRemoveOverride_when_independentMasterResetsOwnOverride() throws Exception {
            SeededMaster master = seedIndependentMaster();
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));

            ResponseEntity<String> response = deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(overrideRows(master.masterId())).as("override row must be gone").isZero();
        }

        @Test
        @DisplayName("INDEPENDENT_MASTER resetting ANOTHER master's override -> 403, victim's override kept")
        void should_return403_when_independentMasterResetsAnotherMastersOverride() throws Exception {
            SeededMaster victim = seedIndependentMaster();
            putOverride(victim.masterId(), victim.user(), iv(9, 0, 20, 0));
            SeededMaster attacker = seedIndependentMaster();

            ResponseEntity<String> response = deleteOverride(victim.masterId(), attacker.user(), FUTURE_DATE, "");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(overrideRows(victim.masterId())).isEqualTo(1L);
        }

        @Test
        @DisplayName("SALON_OWNER resetting an override of a master in THEIR salon -> 204")
        void should_return204_when_salonOwnerResetsOverrideInOwnSalon() throws Exception {
            SeededSalon salon = seedSalon();
            SeededMaster master = seedSalonMaster(salon);
            putOverride(master.masterId(), salon.owner(), iv(9, 0, 20, 0));

            ResponseEntity<String> response = deleteOverride(master.masterId(), salon.owner(), FUTURE_DATE, "");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(overrideRows(master.masterId())).isZero();
        }

        @Test
        @DisplayName("SALON_ADMIN resetting an override of a master in THEIR salon -> 204")
        void should_return204_when_salonAdminResetsOverrideInOwnSalon() throws Exception {
            SeededSalon salon = seedSalon();
            SeededMaster master = seedSalonMaster(salon);
            putOverride(master.masterId(), salon.owner(), iv(9, 0, 20, 0));

            ResponseEntity<String> response = deleteOverride(master.masterId(), salon.admin(), FUTURE_DATE, "");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(overrideRows(master.masterId())).isZero();
        }

        @Test
        @DisplayName("SALON_OWNER of a DIFFERENT salon -> 403, override kept")
        void should_return403_when_salonOwnerOfAnotherSalonResetsOverride() throws Exception {
            SeededSalon salon = seedSalon();
            SeededMaster master = seedSalonMaster(salon);
            putOverride(master.masterId(), salon.owner(), iv(9, 0, 20, 0));
            SeededSalon foreign = seedSalon();

            ResponseEntity<String> response = deleteOverride(master.masterId(), foreign.owner(), FUTURE_DATE, "");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(overrideRows(master.masterId())).isEqualTo(1L);
        }

        @Test
        @DisplayName("SALON_MASTER (read-only calendar), even on their own master row -> 403, override kept")
        void should_return403_when_salonMasterResetsOverride() throws Exception {
            SeededSalon salon = seedSalon();
            SeededMaster master = seedSalonMaster(salon);
            putOverride(master.masterId(), salon.owner(), iv(9, 0, 20, 0));

            ResponseEntity<String> response = deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(overrideRows(master.masterId())).isEqualTo(1L);
        }

        @Test
        @DisplayName("CLIENT -> 403, override kept")
        void should_return403_when_clientResetsOverride() throws Exception {
            SeededMaster master = seedIndependentMaster();
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));

            ResponseEntity<String> response =
                    deleteOverride(master.masterId(), seedUser(Role.CLIENT), FUTURE_DATE, "");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(overrideRows(master.masterId())).isEqualTo(1L);
        }

        @Test
        @DisplayName("anonymous -> 401, override kept")
        void should_return401_when_anonymousResetsOverride() throws Exception {
            SeededMaster master = seedIndependentMaster();
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));

            ResponseEntity<String> response = deleteOverride(master.masterId(), null, FUTURE_DATE, "");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(overrideRows(master.masterId())).isEqualTo(1L);
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // The conflict gate on DELETE
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("DELETE overrides/{date} — conflict gate (SCH-21/22/25/37/51)")
    class ConflictGate {

        @Test
        @DisplayName("override 09-20 + CONFIRMED 10:00 + template 14:30-21 -> DELETE without the flag = 409; "
                + "override row kept, booking CONFIRMED, no notification")
        void should_return409AndKeepEverything_when_resetWouldStrandBookingAndFlagIsMissing() throws Exception {
            Stranded s = masterWithBookingOutsideTemplate();

            ResponseEntity<String> response = deleteOverride(s.master().masterId(), s.master().user(), FUTURE_DATE, "");

            assertThat(response.getStatusCode())
                    .as("missing cancelOverlapping defaults to false — body: %s", response.getBody())
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(objectMapper.readTree(response.getBody()).path("message").asText())
                    .as("the conflict message is redacted at the client boundary (GlobalExceptionHandler)")
                    .isEqualTo(CONFLICT_MESSAGE);
            assertThat(overrideRows(s.master().masterId())).as("override row must survive a rejected reset").isEqualTo(1L);
            assertThat(bookingStatus(s.bookingId())).isEqualTo("CONFIRMED");
            assertThat(statusChangedRows(s.bookingId())).isZero();
        }

        @Test
        @DisplayName("explicit cancelOverlapping=false behaves like the default -> 409")
        void should_return409_when_cancelOverlappingIsExplicitlyFalse() throws Exception {
            Stranded s = masterWithBookingOutsideTemplate();

            ResponseEntity<String> response =
                    deleteOverride(s.master().masterId(), s.master().user(), FUTURE_DATE, "?cancelOverlapping=false");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(objectMapper.readTree(response.getBody()).path("message").asText())
                    .isEqualTo(CONFLICT_MESSAGE);
            assertThat(overrideRows(s.master().masterId())).isEqualTo(1L);
            assertThat(bookingStatus(s.bookingId())).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("cancelOverlapping=true -> 204, override removed, booking DECLINED / PROVIDER_UNAVAILABLE, "
                + "exactly one STATUS_CHANGED outbox row")
        void should_declineBookingAndNotify_when_cancelOverlappingIsTrue() throws Exception {
            Stranded s = masterWithBookingOutsideTemplate();

            ResponseEntity<String> response =
                    deleteOverride(s.master().masterId(), s.master().user(), FUTURE_DATE, "?cancelOverlapping=true");

            assertThat(response.getStatusCode()).as("body: %s", response.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(overrideRows(s.master().masterId())).isZero();
            assertThat(bookingStatus(s.bookingId())).isEqualTo("DECLINED");
            assertThat(jdbcTemplate.queryForObject("SELECT cancellation_reason FROM bookings WHERE id = ?",
                    String.class, s.bookingId())).isEqualTo("PROVIDER_UNAVAILABLE");
            assertThat(statusChangedRows(s.bookingId()))
                    .as("SCH-37: a reset-driven decline notifies like any provider decline").isEqualTo(1L);
        }

        @Test
        @DisplayName("booking inside the TEMPLATE hours -> 204 without the flag, booking untouched, no outbox row")
        void should_clearWithoutDeclining_when_bookingIsInsideTemplateHours() throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplate(master, iv(14, 30, 21, 0));
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));
            UUID bookingId = insertConfirmedBooking(master, LocalTime.of(15, 0), LocalTime.of(16, 0));

            ResponseEntity<String> response = deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "");

            assertThat(response.getStatusCode()).as("body: %s", response.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(overrideRows(master.masterId())).isZero();
            assertThat(bookingStatus(bookingId)).isEqualTo("CONFIRMED");
            assertThat(statusChangedRows(bookingId)).isZero();
        }

        @Test
        @DisplayName("booking inside EXTRA hours (outside the template) survives the reset: 204 without the flag")
        void should_keepBooking_when_itIsInsideExtraHoursAfterReset() throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplate(master, iv(14, 30, 21, 0));
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));
            addExtras(master, iv(7, 0, 8, 0));
            UUID bookingId = insertConfirmedBooking(master, LocalTime.of(7, 15), LocalTime.of(7, 45));

            ResponseEntity<String> response = deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "");

            assertThat(response.getStatusCode())
                    .as("the intended availability is template day UNION extras (SCH-47) — body: %s", response.getBody())
                    .isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(overrideRows(master.masterId())).isZero();
            assertThat(bookingStatus(bookingId)).isEqualTo("CONFIRMED");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM schedule_extra_hours WHERE master_id = ?", Long.class, master.masterId()))
                    .as("a reset never touches extras (SCH-47)").isEqualTo(1L);
        }

        @Test
        @DisplayName("no override on the date -> idempotent 204 no-op, a booking outside the template is left alone")
        void should_beNoOp_when_dateHasNoOverride() throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplate(master, iv(14, 30, 21, 0));
            UUID bookingId = insertConfirmedBooking(master, LocalTime.of(10, 0), LocalTime.of(11, 0));

            ResponseEntity<String> response = deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(bookingStatus(bookingId)).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("guest (LINK) booking outside the template -> reset with cancelOverlapping=true declines it, "
                + "one STATUS_CHANGED row")
        void should_declineGuestBooking_when_resetWithCancelOverlapping() throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplate(master, iv(14, 30, 21, 0));
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));
            UUID guestBookingId = insertConfirmedGuestBooking(master, LocalTime.of(10, 0), LocalTime.of(11, 0));

            ResponseEntity<String> rejected = deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "");
            ResponseEntity<String> response =
                    deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "?cancelOverlapping=true");

            assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(response.getStatusCode()).as("body: %s", response.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(overrideRows(master.masterId())).isZero();
            assertThat(bookingStatus(guestBookingId)).isEqualTo("DECLINED");
            assertThat(jdbcTemplate.queryForObject("SELECT cancellation_reason FROM bookings WHERE id = ?",
                    String.class, guestBookingId)).isEqualTo("PROVIDER_UNAVAILABLE");
            assertThat(statusChangedRows(guestBookingId)).isEqualTo(1L);
        }

        @Test
        @DisplayName("appointment: only the child outside the template declines, header stays CONFIRMED")
        void should_declineOnlyStrandedChild_when_resetStrandsOneAppointmentItem() throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplate(master, iv(10, 0, 21, 0));
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));
            UUID appointmentId = seedAppointmentVisit(master, 3);

            ResponseEntity<String> response =
                    deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "?cancelOverlapping=true");

            assertThat(response.getStatusCode()).as("body: %s", response.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(childStatuses(appointmentId)).containsExactly("DECLINED", "CONFIRMED", "CONFIRMED");
            assertThat(appointmentStatus(appointmentId)).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("appointment: every child outside the template -> all decline, header collapses to DECLINED")
        void should_collapseHeader_when_resetStrandsEveryAppointmentItem() throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplate(master, iv(14, 30, 21, 0));
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));
            UUID appointmentId = seedAppointmentVisit(master, 2);

            ResponseEntity<String> response =
                    deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "?cancelOverlapping=true");

            assertThat(response.getStatusCode()).as("body: %s", response.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(childStatuses(appointmentId)).containsExactly("DECLINED", "DECLINED");
            assertThat(appointmentStatus(appointmentId)).isEqualTo("DECLINED");
        }

        @Test
        @DisplayName("101 stranded bookings + cancelOverlapping=true -> 409 (abuse cap), nothing declined, override kept")
        void should_return409AndDeclineNothing_when_resetStrandsMoreThanCap() throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplate(master, iv(14, 30, 21, 0));
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));
            OffsetDateTime base = kyiv(LocalTime.of(0, 0));
            jdbcTemplate.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, status, "
                            + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                            + "buffer_minutes_at_booking, booking_source, created_at, updated_at) "
                            + "SELECT gen_random_uuid(), ?, ?, ?, 'CONFIRMED', "
                            + "  ? + (n || ' minutes')::interval, ? + ((n+1) || ' minutes')::interval, "
                            + "  500.00, 1, 0, 'APP', NOW(), NOW() "
                            + "FROM generate_series(0, 100) AS n",
                    seedUser(Role.CLIENT).userId(), master.masterId(), createMasterService(master, "Cap service"),
                    base, base);

            ResponseEntity<String> response =
                    deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "?cancelOverlapping=true");

            assertThat(response.getStatusCode()).as("body: %s", response.getBody()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(objectMapper.readTree(response.getBody()).path("message").asText()).isEqualTo(CONFLICT_MESSAGE);
            assertThat(overrideRows(master.masterId())).isEqualTo(1L);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bookings WHERE master_id = ? AND status = 'CONFIRMED'",
                    Long.class, master.masterId())).isEqualTo(101L);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM notification_outbox WHERE event_type = 'STATUS_CHANGED'", Long.class))
                    .isZero();
        }

        @Test
        @DisplayName("repeated DELETEs exhaust the override write bucket -> 429 (shared with PUT; no-op dates are cheap)")
        void should_return429_when_deleteExceedsOverrideWriteCapacity() throws Exception {
            SeededMaster master = seedIndependentMaster();
            int capacity = 50; // RateLimitConfig#scheduleOverrideWriteCapacity default (no test override)

            for (int i = 0; i < capacity; i++) {
                ResponseEntity<String> ok = deleteOverride(master.masterId(), master.user(),
                        FUTURE_DATE.plusDays(i), "");
                assertThat(ok.getStatusCode()).as("DELETE #%d", i + 1).isEqualTo(HttpStatus.NO_CONTENT);
            }
            ResponseEntity<String> throttled = deleteOverride(master.masterId(), master.user(),
                    FUTURE_DATE.plusDays(capacity), "");

            assertThat(throttled.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        }

        @Test
        @DisplayName("past date -> 400, nothing declined (the date check precedes the guarded write)")
        void should_return400_when_dateIsInThePast() throws Exception {
            SeededMaster master = seedIndependentMaster();
            LocalDate yesterday = LocalDate.now(TimeZones.KYIV).minusDays(1);

            ResponseEntity<String> response = deleteOverride(
                    master.masterId(), master.user(), yesterday, "?cancelOverlapping=true");

            assertThat(response.getStatusCode()).as("body: %s", response.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(objectMapper.readTree(response.getBody()).path("success").asBoolean(true)).isFalse();
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Preview kind = CLEAR
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("POST overrides/conflicts kind=CLEAR")
    class ClearPreview {

        @Test
        @DisplayName("reports the stranded booking and writes nothing (override, booking, outbox untouched)")
        void should_reportConflictAndWriteNothing_when_previewingClear() throws Exception {
            Stranded s = masterWithBookingOutsideTemplate();

            ResponseEntity<String> response =
                    previewClear(s.master().masterId(), s.master().user(), FUTURE_DATE, FUTURE_DATE);

            assertThat(response.getStatusCode()).as("body: %s", response.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode preview = data(response);
            assertThat(preview.path("totalCount").asInt()).isEqualTo(1);
            assertThat(preview.path("truncated").asBoolean()).isFalse();
            assertThat(preview.path("conflicts").get(0).path("bookingId").asText())
                    .isEqualTo(s.bookingId().toString());
            assertThat(overrideRows(s.master().masterId())).isEqualTo(1L);
            assertThat(bookingStatus(s.bookingId())).isEqualTo("CONFIRMED");
            assertThat(statusChangedRows(s.bookingId())).isZero();
        }

        @Test
        @DisplayName("booking inside template hours -> empty preview")
        void should_returnNoConflicts_when_bookingIsInsideTemplateHours() throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplate(master, iv(14, 30, 21, 0));
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));
            insertConfirmedBooking(master, LocalTime.of(15, 0), LocalTime.of(16, 0));

            ResponseEntity<String> response = previewClear(master.masterId(), master.user(), FUTURE_DATE, FUTURE_DATE);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(data(response).path("totalCount").asInt()).isZero();
        }

        @Test
        @DisplayName("multi-date CLEAR (3 dates, override on the middle one only) -> only the overridden date can conflict")
        void should_reportOnlyOverriddenDate_when_previewingMultiDateRange() throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplateAllDays(master, iv(14, 30, 21, 0));
            LocalDate middle = FUTURE_DATE.plusDays(1);
            putOverrideOn(master, middle, iv(9, 0, 20, 0));
            insertConfirmedBookingOn(master, FUTURE_DATE, LocalTime.of(10, 0), LocalTime.of(11, 0));
            UUID strandedId = insertConfirmedBookingOn(master, middle, LocalTime.of(10, 0), LocalTime.of(11, 0));
            insertConfirmedBookingOn(master, FUTURE_DATE.plusDays(2), LocalTime.of(10, 0), LocalTime.of(11, 0));

            ResponseEntity<String> response =
                    previewClear(master.masterId(), master.user(), FUTURE_DATE, FUTURE_DATE.plusDays(2));

            assertThat(response.getStatusCode()).as("body: %s", response.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode preview = data(response);
            assertThat(preview.path("totalCount").asInt())
                    .as("dates without an override change nothing and never conflict").isEqualTo(1);
            assertThat(preview.path("conflicts").get(0).path("bookingId").asText()).isEqualTo(strandedId.toString());
        }

        @Test
        @DisplayName("a CLEAR body carrying intervals is rejected -> 400")
        void should_return400_when_clearCarriesIntervals() throws Exception {
            SeededMaster master = seedIndependentMaster();

            ResponseEntity<String> response = exchange(HttpMethod.POST,
                    "/" + master.masterId() + "/overrides/conflicts", master.user(),
                    Map.of("from", FUTURE_DATE.toString(), "to", FUTURE_DATE.toString(), "kind", "CLEAR",
                            "intervals", List.of(Map.of("startTime", "09:00", "endTime", "10:00"))));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }

        @Test
        @DisplayName("CLIENT previewing CLEAR -> 403")
        void should_return403_when_clientPreviewsClear() throws Exception {
            SeededMaster master = seedIndependentMaster();

            ResponseEntity<String> response =
                    previewClear(master.masterId(), seedUser(Role.CLIENT), FUTURE_DATE, FUTURE_DATE);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Slot-cache eviction
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("slot cache eviction")
    class CacheEviction {

        @Test
        @DisplayName("a committed reset evicts the master's slot caches")
        void should_evictMasterCaches_when_resetCommits() throws Exception {
            SeededMaster master = seedIndependentMaster();
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));
            clearInvocations(cachePrefixEvictor);

            deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "");

            verify(cachePrefixEvictor, atLeastOnce()).evictByMasterPrefix(eq(master.masterId()), any(String[].class));
        }

        @Test
        @DisplayName("behavioural: a cached slot list is dropped by the reset and the next read reflects template hours")
        void should_serveTemplateSlots_when_resetEvictsCachedOverrideSlots() throws Exception {
            SeededMaster master = seedIndependentMaster();
            UUID masterServiceId = createMasterService(master, "Slot service");
            Actor client = seedUser(Role.CLIENT);
            postTemplate(master, iv(14, 30, 21, 0));
            putOverride(master.masterId(), master.user(), iv(9, 0, 20, 0));
            JsonNode before = slotsOf(master, masterServiceId, client);
            assertThat(hasSlotStartingAt(before, LocalTime.of(9, 0))).as("override hours are bookable").isTrue();
            assertThat(slotsCacheHoldsEntryFor(master.masterId())).as("slot list is cached").isTrue();

            ResponseEntity<String> response = deleteOverride(master.masterId(), master.user(), FUTURE_DATE, "");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(slotsCacheHoldsEntryFor(master.masterId())).as("reset evicted the cached entry").isFalse();
            JsonNode after = slotsOf(master, masterServiceId, client);
            assertThat(hasSlotStartingAt(after, LocalTime.of(9, 0))).as("override hours are gone").isFalse();
            assertThat(hasSlotStartingAt(after, LocalTime.of(14, 30))).as("template hours are served").isTrue();
        }

        @Test
        @DisplayName("a rejected (409) reset evicts nothing — the write rolled back")
        void should_notEvict_when_resetIsRejectedWith409() throws Exception {
            Stranded s = masterWithBookingOutsideTemplate();
            clearInvocations(cachePrefixEvictor);

            ResponseEntity<String> response = deleteOverride(s.master().masterId(), s.master().user(), FUTURE_DATE, "");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            verify(cachePrefixEvictor, never()).evictByMasterPrefix(eq(s.master().masterId()), any(String[].class));
        }
    }
}
