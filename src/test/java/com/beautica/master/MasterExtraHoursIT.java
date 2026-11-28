package com.beautica.master;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.common.TimeZones;
import com.beautica.common.cache.MasterCachePrefixEvictor;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.dto.ExtraHoursConflictQueryRequest;
import com.beautica.master.dto.ExtraHoursRequest;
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
import static org.mockito.Mockito.verify;

/**
 * B561/B562 — the extra-hours endpoints through the FULL HTTP stack (real filter chain, real
 * {@code @PreAuthorize}, real services, real Postgres): authorization matrix per role, the {@code /add}
 * subtraction/merge semantics, validation, the booking-conflict gate of PUT/DELETE (409 / cancelOverlapping /
 * the 100 cap), the D7 DAY_OFF removal, and "templates, CUSTOM_HOURS overrides and override deletes never touch
 * extras". Bookings are seeded via SQL, as in {@code MasterScheduleOverrideConflictIT}.
 */
@DisplayName("Extra hours (B561/B562) — endpoints, authorization, conflicts, D7 (real Postgres)")
class MasterExtraHoursIT extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/masters";
    private static final LocalDate FUTURE_DATE = LocalDate.now(TimeZones.KYIV).plusDays(30);

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoSpyBean
    private MasterCachePrefixEvictor cachePrefixEvictor;

    // ══════════════════════════════════════════════════════════════════════════════════
    // Fixtures
    // ══════════════════════════════════════════════════════════════════════════════════

    private record Actor(UUID userId, String email, Role role) {}

    private record SeededMaster(UUID masterId, Actor user) {}

    private record SeededSalon(UUID salonId, Actor owner, Actor admin) {}

    private Actor seedUser(Role role) {
        UUID userId = UUID.randomUUID();
        String email = role.name().toLowerCase() + "-xh-" + userId + "@beautica.test";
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
                salonId, owner.userId(), "XH salon " + salonId, testCityId());
        UUID adminId = UUID.randomUUID();
        String adminEmail = "salonadmin-xh-" + adminId + "@beautica.test";
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, salon_id, first_name, last_name, "
                + "is_active, email_verified) VALUES (?, ?, 'x', 'SALON_ADMIN', ?, 'Fn', 'Ln', true, true)",
                adminId, adminEmail, salonId);
        return new SeededSalon(salonId, owner, new Actor(adminId, adminEmail, Role.SALON_ADMIN));
    }

    private SeededMaster seedSalonMaster(SeededSalon salon, Role userRole, String masterType, Actor user) {
        Actor masterUser = user != null ? user : seedUser(userRole);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, review_count, is_active, "
                + "created_at, updated_at) VALUES (?, ?, ?, ?, 0, true, NOW(), NOW())",
                masterId, masterUser.userId(), salon.salonId(), masterType);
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

    private UUID insertConfirmedBooking(UUID clientId, UUID masterId, UUID masterServiceId,
                                        OffsetDateTime startsAt, OffsetDateTime endsAt) {
        UUID bookingId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, status, "
                        + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                        + "buffer_minutes_at_booking, booking_source, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'CONFIRMED', ?, ?, 500.00, 60, 0, 'APP', NOW(), NOW())",
                bookingId, clientId, masterId, masterServiceId, startsAt, endsAt);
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

    private ResponseEntity<String> list(UUID masterId, Actor actor) throws Exception {
        return exchange(HttpMethod.GET, "/" + masterId + "/extra-hours?from=" + FUTURE_DATE + "&to="
                + FUTURE_DATE.plusDays(1), actor, null);
    }

    private ResponseEntity<String> add(UUID masterId, Actor actor, LocalDate date, AddExtraHoursRequest body)
            throws Exception {
        return exchange(HttpMethod.POST, "/" + masterId + "/extra-hours/" + date + "/add", actor, body);
    }

    private ResponseEntity<String> addWindows(UUID masterId, Actor actor, WorkIntervalDto... windows)
            throws Exception {
        return add(masterId, actor, FUTURE_DATE, new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(windows), null));
    }

    private ResponseEntity<String> put(UUID masterId, Actor actor, ExtraHoursRequest body) throws Exception {
        return exchange(HttpMethod.PUT, "/" + masterId + "/extra-hours/" + FUTURE_DATE, actor, body);
    }

    private ResponseEntity<String> putWindows(UUID masterId, Actor actor, boolean cancelOverlapping,
                                              WorkIntervalDto... windows) throws Exception {
        return put(masterId, actor, new ExtraHoursRequest(WeekdayMode.INTERVAL, List.of(windows), null, cancelOverlapping));
    }

    private ResponseEntity<String> delete(UUID masterId, Actor actor, boolean cancelOverlapping) throws Exception {
        return exchange(HttpMethod.DELETE, "/" + masterId + "/extra-hours/" + FUTURE_DATE
                + "?cancelOverlapping=" + cancelOverlapping, actor, null);
    }

    private ResponseEntity<String> conflicts(UUID masterId, Actor actor, ExtraHoursConflictQueryRequest body)
            throws Exception {
        return exchange(HttpMethod.POST, "/" + masterId + "/extra-hours/conflicts", actor, body);
    }

    private ResponseEntity<String> putOverride(UUID masterId, Actor actor, ScheduleOverrideRequest body)
            throws Exception {
        return exchange(HttpMethod.PUT, "/" + masterId + "/overrides/" + body.date(), actor, body);
    }

    private ResponseEntity<String> postTemplate(UUID masterId, Actor actor, WorkIntervalDto... intervals)
            throws Exception {
        return exchange(HttpMethod.POST, "/" + masterId + "/weekly-schedules", actor, new WeeklyScheduleRequest(
                FUTURE_DATE, null,
                List.of(new WeeklyScheduleDayRequest(FUTURE_DATE.getDayOfWeek().getValue(), List.of(intervals)))));
    }

    private JsonNode data(ResponseEntity<String> response) throws Exception {
        return objectMapper.readTree(response.getBody()).path("data");
    }

    private JsonNode effectiveDay(UUID masterId, Actor actor) throws Exception {
        ResponseEntity<String> response = exchange(HttpMethod.GET, "/" + masterId + "/effective-schedule?from="
                + FUTURE_DATE + "&to=" + FUTURE_DATE, actor, null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return data(response).get(0);
    }

    private long extrasRows(UUID masterId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM schedule_extra_hours WHERE master_id = ?", Long.class, masterId);
    }

    private List<String> storedWindows(UUID masterId) {
        return jdbcTemplate.queryForList(
                "SELECT i.start_time || '-' || i.end_time FROM schedule_extra_hours_intervals i "
                        + "JOIN schedule_extra_hours e ON e.id = i.extra_id WHERE e.master_id = ? "
                        + "ORDER BY i.start_time", String.class, masterId);
    }

    private String bookingStatus(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, bookingId);
    }

    private static List<String> windowsOf(JsonNode intervals) {
        return java.util.stream.StreamSupport.stream(intervals.spliterator(), false)
                .map(n -> n.path("startTime").asText() + "-" + n.path("endTime").asText()).toList();
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Authorization (SCH § 2 roles rows)
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("authorization")
    class Authorization {

        private void assertAllWritesStatus(SeededMaster target, Actor actor, HttpStatus expected) throws Exception {
            assertThat(add(target.masterId(), actor, FUTURE_DATE.plusDays(3), new AddExtraHoursRequest(
                    WeekdayMode.INTERVAL, List.of(iv(10, 0, 11, 0)), null)).getStatusCode())
                    .as("POST add").isEqualTo(expected);
            assertThat(putWindows(target.masterId(), actor, false, iv(10, 0, 11, 0)).getStatusCode())
                    .as("PUT").isEqualTo(expected);
            assertThat(delete(target.masterId(), actor, false).getStatusCode())
                    .as("DELETE").isEqualTo(expected);
            assertThat(conflicts(target.masterId(), actor,
                    new ExtraHoursConflictQueryRequest(FUTURE_DATE, null, null, null)).getStatusCode())
                    .as("POST conflicts").isEqualTo(expected);
        }

        @Test
        @DisplayName("owning INDEPENDENT_MASTER reads and adds")
        void should_allowOwner_when_independentMasterOwnsTheSchedule() throws Exception {
            SeededMaster master = seedIndependentMaster();

            assertThat(list(master.masterId(), master.user()).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(addWindows(master.masterId(), master.user(), iv(10, 0, 11, 0)).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("another INDEPENDENT_MASTER is denied on every endpoint (403)")
        void should_forbidForeignMaster_onEveryEndpoint() throws Exception {
            SeededMaster victim = seedIndependentMaster();
            SeededMaster attacker = seedIndependentMaster();

            assertThat(list(victim.masterId(), attacker.user()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertAllWritesStatus(victim, attacker.user(), HttpStatus.FORBIDDEN);
            assertThat(extrasRows(victim.masterId())).isZero();
        }

        @Test
        @DisplayName("CLIENT is denied on every endpoint (403)")
        void should_forbidClient_onEveryEndpoint() throws Exception {
            SeededMaster master = seedIndependentMaster();
            Actor client = seedUser(Role.CLIENT);

            assertThat(list(master.masterId(), client).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertAllWritesStatus(master, client, HttpStatus.FORBIDDEN);
        }

        @Test
        @DisplayName("anonymous is rejected on every endpoint (401)")
        void should_rejectAnonymous_onEveryEndpoint() throws Exception {
            SeededMaster master = seedIndependentMaster();

            assertThat(list(master.masterId(), null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertAllWritesStatus(master, null, HttpStatus.UNAUTHORIZED);
        }

        @Test
        @DisplayName("SALON_MASTER reads own schedule's extras but cannot write (403)")
        void should_allowReadAndForbidWrites_when_salonMasterIsTheMasterHimself() throws Exception {
            SeededSalon salon = seedSalon();
            SeededMaster staff = seedSalonMaster(salon, Role.SALON_MASTER, "SALON_MASTER", null);

            assertThat(list(staff.masterId(), staff.user()).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertAllWritesStatus(staff, staff.user(), HttpStatus.FORBIDDEN);
        }

        @Test
        @DisplayName("SALON_OWNER and SALON_ADMIN of the master's salon may add; the owner's own master row too")
        void should_allowSalonManagement_when_actorManagesTheMastersSalon() throws Exception {
            SeededSalon salon = seedSalon();
            SeededMaster staff = seedSalonMaster(salon, Role.SALON_MASTER, "SALON_MASTER", null);
            SeededMaster ownersOwnRow = seedSalonMaster(salon, null, "SALON_OWNER", salon.owner());

            assertThat(addWindows(staff.masterId(), salon.owner(), iv(10, 0, 11, 0)).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            assertThat(addWindows(staff.masterId(), salon.admin(), iv(14, 0, 15, 0)).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            assertThat(addWindows(ownersOwnRow.masterId(), salon.owner(), iv(10, 0, 11, 0)).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("the owner/admin of ANOTHER salon is denied (403)")
        void should_forbidOtherSalonManagement() throws Exception {
            SeededSalon salon = seedSalon();
            SeededSalon other = seedSalon();
            SeededMaster staff = seedSalonMaster(salon, Role.SALON_MASTER, "SALON_MASTER", null);

            assertThat(addWindows(staff.masterId(), other.owner(), iv(10, 0, 11, 0)).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(addWindows(staff.masterId(), other.admin(), iv(10, 0, 11, 0)).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(list(staff.masterId(), other.owner()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(extrasRows(staff.masterId())).isZero();
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // /add semantics + reads + validation
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("add / list / effective schedule")
    class AddAndRead {

        @Test
        @DisplayName("add on a date without schedule stores the window and the day shows base + merged view")
        void should_storeAndExposeExtra_when_addedOnANoScheduleDate() throws Exception {
            SeededMaster master = seedIndependentMaster();

            ResponseEntity<String> response = addWindows(master.masterId(), master.user(), iv(10, 0, 11, 30));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode day = data(response);
            assertThat(day.path("source").asText()).isEqualTo("NO_SCHEDULE");
            assertThat(day.path("intervals")).isEmpty();
            assertThat(windowsOf(day.path("extra").path("intervals"))).containsExactly("10:00:00-11:30:00");
            assertThat(windowsOf(day.path("availableIntervals"))).containsExactly("10:00:00-11:30:00");
            assertThat(day.has("availableWindows")).isFalse();
            assertThat(effectiveDay(master.masterId(), master.user()).path("extra").path("mode").asText())
                    .isEqualTo("INTERVAL");
            JsonNode listed = data(list(master.masterId(), master.user()));
            assertThat(listed).hasSize(1);
            assertThat(listed.get(0).path("date").asText()).isEqualTo(FUTURE_DATE.toString());
        }

        @Test
        @DisplayName("add twice merges touching windows into one stored window")
        void should_mergeIntoOneWindow_when_secondAddTouchesTheFirst() throws Exception {
            SeededMaster master = seedIndependentMaster();

            addWindows(master.masterId(), master.user(), iv(10, 0, 11, 30));
            addWindows(master.masterId(), master.user(), iv(11, 30, 12, 0));

            assertThat(storedWindows(master.masterId())).containsExactly("10:00:00-12:00:00");
        }

        @Test
        @DisplayName("add over a template stores only the part outside it; fully inside stores nothing")
        void should_storeOnlyOutsideThePart_when_templateAlreadyCoversMostOfTheRequest() throws Exception {
            SeededMaster master = seedIndependentMaster();
            assertThat(postTemplate(master.masterId(), master.user(), iv(9, 0, 18, 0)).getStatusCode())
                    .isEqualTo(HttpStatus.CREATED);

            ResponseEntity<String> inside = addWindows(master.masterId(), master.user(), iv(10, 0, 12, 0));
            assertThat(inside.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(extrasRows(master.masterId())).as("nothing new to store").isZero();

            ResponseEntity<String> beyond = addWindows(master.masterId(), master.user(), iv(9, 0, 19, 30));
            assertThat(beyond.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(storedWindows(master.masterId())).containsExactly("18:00:00-19:30:00");
            JsonNode day = data(beyond);
            assertThat(windowsOf(day.path("intervals"))).containsExactly("09:00:00-18:00:00");
            assertThat(windowsOf(day.path("availableIntervals"))).containsExactly("09:00:00-19:30:00");
        }

        @Test
        @DisplayName("mode mismatch on a working base answers 400 with data.code EXTRA_MODE_MISMATCH")
        void should_answer400WithCode_when_modeDiffersFromTheWorkingBase() throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplate(master.masterId(), master.user(), iv(9, 0, 18, 0));

            ResponseEntity<String> response = add(master.masterId(), master.user(), FUTURE_DATE,
                    new AddExtraHoursRequest(WeekdayMode.EXPLICIT_TIMES, null, List.of(LocalTime.of(19, 0))));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(data(response).path("code").asText()).isEqualTo("EXTRA_MODE_MISMATCH");
            assertThat(extrasRows(master.masterId())).isZero();
        }

        @Test
        @DisplayName("mixing modes with stored extras answers 400 EXTRA_MODE_MISMATCH")
        void should_answer400_when_addingTheOtherModeToStoredExtras() throws Exception {
            SeededMaster master = seedIndependentMaster();
            addWindows(master.masterId(), master.user(), iv(10, 0, 11, 0));

            ResponseEntity<String> response = add(master.masterId(), master.user(), FUTURE_DATE,
                    new AddExtraHoursRequest(WeekdayMode.EXPLICIT_TIMES, null, List.of(LocalTime.of(15, 0))));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(data(response).path("code").asText()).isEqualTo("EXTRA_MODE_MISMATCH");
        }

        @Test
        @DisplayName("invalid requests answer 400 and store nothing")
        void should_answer400_when_requestIsInvalid() throws Exception {
            SeededMaster master = seedIndependentMaster();
            UUID id = master.masterId();
            Actor owner = master.user();

            assertThat(add(id, owner, LocalDate.now(TimeZones.KYIV).minusDays(1), new AddExtraHoursRequest(
                    WeekdayMode.INTERVAL, List.of(iv(10, 0, 11, 0)), null)).getStatusCode())
                    .as("past date").isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(addWindows(id, owner, iv(10, 0, 10, 10)).getStatusCode())
                    .as("shorter than 15 minutes").isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(addWindows(id, owner, iv(10, 3, 11, 0)).getStatusCode())
                    .as("off the 5-minute grid").isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(addWindows(id, owner, iv(18, 0, 10, 0)).getStatusCode())
                    .as("crosses midnight / end before start").isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(addWindows(id, owner, new WorkIntervalDto(LocalTime.of(23, 0), LocalTime.of(23, 59, 30)))
                    .getStatusCode()).as("past 23:59").isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(add(id, owner, FUTURE_DATE, new AddExtraHoursRequest(
                    WeekdayMode.INTERVAL, List.of(iv(10, 0, 11, 0)), List.of(LocalTime.of(12, 0)))).getStatusCode())
                    .as("both lists").isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(add(id, owner, FUTURE_DATE, new AddExtraHoursRequest(null, List.of(iv(10, 0, 11, 0)), null))
                    .getStatusCode()).as("no mode").isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(add(id, owner, FUTURE_DATE, new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(), null))
                    .getStatusCode()).as("empty").isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(extrasRows(id)).isZero();
        }

        @Test
        @DisplayName("concurrent adds on the same date serialize: both windows are kept, neither request 500s")
        void should_keepBothWindows_when_twoAddsRunConcurrentlyOnTheSameDate() throws Exception {
            SeededMaster master = seedIndependentMaster();
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                java.util.concurrent.Callable<HttpStatus> morning = () -> {
                    start.await();
                    return HttpStatus.valueOf(addWindows(master.masterId(), master.user(), iv(10, 0, 11, 0))
                            .getStatusCode().value());
                };
                java.util.concurrent.Callable<HttpStatus> afternoon = () -> {
                    start.await();
                    return HttpStatus.valueOf(addWindows(master.masterId(), master.user(), iv(14, 0, 15, 0))
                            .getStatusCode().value());
                };
                var first = pool.submit(morning);
                var second = pool.submit(afternoon);
                start.countDown();

                assertThat(first.get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(HttpStatus.OK);
                assertThat(second.get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(HttpStatus.OK);
            } finally {
                pool.shutdownNow();
            }

            assertThat(extrasRows(master.masterId())).isEqualTo(1);
            assertThat(storedWindows(master.masterId())).containsExactly("10:00:00-11:00:00", "14:00:00-15:00:00");
        }

        @Test
        @DisplayName("DELETE of a past date answers 400 even with cancelOverlapping, before any scan or decline")
        void should_answer400_when_deletingExtrasOfAPastDate() throws Exception {
            SeededMaster master = seedIndependentMaster();
            LocalDate yesterday = LocalDate.now(TimeZones.KYIV).minusDays(1);
            Actor client = seedUser(Role.CLIENT);
            UUID bookingId = insertConfirmedBooking(client.userId(), master.masterId(),
                    createMasterService(master, "Past"), yesterday.atTime(10, 0).atZone(TimeZones.KYIV).toOffsetDateTime(),
                    yesterday.atTime(11, 0).atZone(TimeZones.KYIV).toOffsetDateTime());

            ResponseEntity<String> response = exchange(HttpMethod.DELETE,
                    "/" + master.masterId() + "/extra-hours/" + yesterday + "?cancelOverlapping=true",
                    master.user(), null);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(bookingStatus(bookingId)).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("the conflicts preview rejects a date beyond the far-future cap with 400")
        void should_answer400_when_previewDateIsBeyondTheCap() throws Exception {
            SeededMaster master = seedIndependentMaster();

            ResponseEntity<String> response = conflicts(master.masterId(), master.user(),
                    new ExtraHoursConflictQueryRequest(LocalDate.now(TimeZones.KYIV).plusYears(3), null, null, null));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }

        @Test
        @DisplayName("every write evicts the master's slot caches")
        void should_evictMasterCaches_when_extrasAreWritten() throws Exception {
            SeededMaster master = seedIndependentMaster();
            clearInvocations(cachePrefixEvictor);

            addWindows(master.masterId(), master.user(), iv(10, 0, 11, 0));
            verify(cachePrefixEvictor, atLeastOnce()).evictByMasterPrefix(eq(master.masterId()), any(String[].class));

            clearInvocations(cachePrefixEvictor);
            putWindows(master.masterId(), master.user(), false, iv(10, 0, 12, 0));
            verify(cachePrefixEvictor, atLeastOnce()).evictByMasterPrefix(eq(master.masterId()), any(String[].class));

            clearInvocations(cachePrefixEvictor);
            delete(master.masterId(), master.user(), false);
            verify(cachePrefixEvictor, atLeastOnce()).evictByMasterPrefix(eq(master.masterId()), any(String[].class));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // PUT / DELETE / preview — the booking-conflict gate (SCH-44)
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("PUT / DELETE / conflicts — stranded bookings")
    class ConflictGate {

        private record Stranded(SeededMaster master, UUID bookingId) {}

        /** Template 09–18 + extras 18–20 and a CONFIRMED booking 19:00–19:30 inside the extras. */
        private Stranded masterWithBookingInsideExtras() throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplate(master.masterId(), master.user(), iv(9, 0, 18, 0));
            addWindows(master.masterId(), master.user(), iv(18, 0, 20, 0));
            Actor client = seedUser(Role.CLIENT);
            UUID bookingId = insertConfirmedBooking(client.userId(), master.masterId(),
                    createMasterService(master, "Manicure"), kyiv(LocalTime.of(19, 0)), kyiv(LocalTime.of(19, 30)));
            return new Stranded(master, bookingId);
        }

        @Test
        @DisplayName("PUT shrinking extras past a booking -> 409, nothing changes; with cancelOverlapping -> declined")
        void should_rejectThenDecline_when_replaceStrandsABooking() throws Exception {
            Stranded s = masterWithBookingInsideExtras();
            UUID id = s.master().masterId();

            ResponseEntity<String> rejected = putWindows(id, s.master().user(), false, iv(18, 0, 18, 30));
            assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(bookingStatus(s.bookingId())).isEqualTo("CONFIRMED");
            assertThat(storedWindows(id)).containsExactly("18:00:00-20:00:00");

            ResponseEntity<String> consented = putWindows(id, s.master().user(), true, iv(18, 0, 18, 30));
            assertThat(consented.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(storedWindows(id)).containsExactly("18:00:00-18:30:00");
            assertThat(bookingStatus(s.bookingId())).isEqualTo("DECLINED");
            assertThat(jdbcTemplate.queryForObject("SELECT cancellation_reason FROM bookings WHERE id = ?",
                    String.class, s.bookingId())).isEqualTo("PROVIDER_UNAVAILABLE");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM notification_outbox WHERE event_type = 'STATUS_CHANGED' AND aggregate_id = ?",
                    Long.class, s.bookingId())).isEqualTo(1L);
        }

        @Test
        @DisplayName("PUT keeping the booking covered -> 200 without declining")
        void should_notDecline_when_replaceStillCoversTheBooking() throws Exception {
            Stranded s = masterWithBookingInsideExtras();

            ResponseEntity<String> response = putWindows(s.master().masterId(), s.master().user(), false,
                    iv(18, 30, 20, 0));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(windowsOf(data(response).path("intervals"))).containsExactly("18:30:00-20:00:00");
            assertThat(bookingStatus(s.bookingId())).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("DELETE of extras holding a booking -> 409; with cancelOverlapping=true -> 204 and declined")
        void should_rejectThenDecline_when_deleteStrandsABooking() throws Exception {
            Stranded s = masterWithBookingInsideExtras();
            UUID id = s.master().masterId();

            assertThat(delete(id, s.master().user(), false).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(extrasRows(id)).isEqualTo(1);
            assertThat(bookingStatus(s.bookingId())).isEqualTo("CONFIRMED");

            assertThat(delete(id, s.master().user(), true).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(extrasRows(id)).isZero();
            assertThat(bookingStatus(s.bookingId())).isEqualTo("DECLINED");
        }

        @Test
        @DisplayName("DELETE where no extras exist is an idempotent 204 even with a booking outside the base")
        void should_answer204_when_deletingDateWithoutExtras() throws Exception {
            SeededMaster master = seedIndependentMaster();
            Actor client = seedUser(Role.CLIENT);
            UUID bookingId = insertConfirmedBooking(client.userId(), master.masterId(),
                    createMasterService(master, "Manicure"), kyiv(LocalTime.of(10, 0)), kyiv(LocalTime.of(11, 0)));

            assertThat(delete(master.masterId(), master.user(), false).getStatusCode())
                    .isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(bookingStatus(bookingId)).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("more than 100 stranded bookings -> 409 even with cancelOverlapping, nothing changes")
        void should_rejectEvenWithConsent_when_moreThanAHundredBookingsWouldBeDeclined() throws Exception {
            SeededMaster master = seedIndependentMaster();
            addWindows(master.masterId(), master.user(), iv(0, 0, 23, 55));
            Actor client = seedUser(Role.CLIENT);
            UUID masterServiceId = createMasterService(master, "Quick");
            for (int minute = 0; minute < 101; minute++) {
                insertConfirmedBooking(client.userId(), master.masterId(), masterServiceId,
                        kyiv(LocalTime.of(5, 0).plusMinutes(minute)), kyiv(LocalTime.of(5, 0).plusMinutes(minute + 1L)));
            }

            ResponseEntity<String> response = putWindows(master.masterId(), master.user(), true, iv(12, 0, 23, 0));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bookings WHERE master_id = ? AND status = 'CONFIRMED'", Long.class,
                    master.masterId())).isEqualTo(101L);
            assertThat(storedWindows(master.masterId())).containsExactly("00:00:00-23:55:00");
        }

        @Test
        @DisplayName("preview lists the stranded booking and writes nothing")
        void should_listStrandedBookingWithoutWriting_when_previewing() throws Exception {
            Stranded s = masterWithBookingInsideExtras();
            UUID id = s.master().masterId();

            ResponseEntity<String> removal = conflicts(id, s.master().user(),
                    new ExtraHoursConflictQueryRequest(FUTURE_DATE, null, null, null));
            ResponseEntity<String> keep = conflicts(id, s.master().user(), new ExtraHoursConflictQueryRequest(
                    FUTURE_DATE, WeekdayMode.INTERVAL, List.of(iv(18, 0, 20, 0)), null));

            assertThat(removal.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(data(removal).path("totalCount").asInt()).isEqualTo(1);
            assertThat(data(removal).path("conflicts").get(0).path("bookingId").asText())
                    .isEqualTo(s.bookingId().toString());
            assertThat(data(keep).path("totalCount").asInt()).isZero();
            assertThat(extrasRows(id)).isEqualTo(1);
            assertThat(bookingStatus(s.bookingId())).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("CUSTOM_HOURS override write leaves a booking inside extras alone; a booking inside the base 409s")
        void should_notStrandBookingInsideExtras_when_customHoursOverrideIsWritten() throws Exception {
            Stranded s = masterWithBookingInsideExtras();
            UUID id = s.master().masterId();
            Actor client = seedUser(Role.CLIENT);
            insertConfirmedBooking(client.userId(), id, createMasterService(s.master(), "Haircut"),
                    kyiv(LocalTime.of(10, 0)), kyiv(LocalTime.of(11, 0)));

            ResponseEntity<String> narrowedPastBase = putOverride(id, s.master().user(),
                    new ScheduleOverrideRequest(FUTURE_DATE, ScheduleExceptionKind.CUSTOM_HOURS, List.of(iv(12, 0, 14, 0))));
            assertThat(narrowedPastBase.getStatusCode())
                    .as("the 10:00 booking sits in neither the new override nor the extras")
                    .isEqualTo(HttpStatus.CONFLICT);

            ResponseEntity<String> keepsBase = putOverride(id, s.master().user(),
                    new ScheduleOverrideRequest(FUTURE_DATE, ScheduleExceptionKind.CUSTOM_HOURS, List.of(iv(9, 0, 12, 0))));
            assertThat(keepsBase.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(bookingStatus(s.bookingId())).as("inside the extras: not stranded").isEqualTo("CONFIRMED");
            assertThat(storedWindows(id)).as("a CUSTOM_HOURS write never touches extras")
                    .containsExactly("18:00:00-20:00:00");
        }

        @Test
        @DisplayName("DAY_OFF override: bookings inside extras count as stranded; consent declines and deletes the extras")
        void should_countExtrasStranded_andDeleteThem_when_dayOffOverrideIsWritten() throws Exception {
            Stranded s = masterWithBookingInsideExtras();
            UUID id = s.master().masterId();
            ScheduleOverrideRequest dayOffNoConsent = new ScheduleOverrideRequest(
                    FUTURE_DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, false);

            assertThat(putOverride(id, s.master().user(), dayOffNoConsent).getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(extrasRows(id)).as("a rejected DAY_OFF keeps the extras").isEqualTo(1);
            assertThat(conflicts(id, s.master().user(), new ExtraHoursConflictQueryRequest(
                    FUTURE_DATE, null, null, null)).getStatusCode()).isEqualTo(HttpStatus.OK);

            ResponseEntity<String> consented = putOverride(id, s.master().user(), new ScheduleOverrideRequest(
                    FUTURE_DATE, ScheduleExceptionKind.DAY_OFF, WeekdayMode.INTERVAL, List.of(), null, true));

            assertThat(consented.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(extrasRows(id)).as("D7: the DAY_OFF write removed the extras").isZero();
            assertThat(bookingStatus(s.bookingId())).isEqualTo("DECLINED");
            assertThat(effectiveDay(id, s.master().user()).path("extra").isNull()).isTrue();
        }

        @Test
        @DisplayName("DAY_OFF override on a date with extras and no bookings deletes the extras")
        void should_deleteExtras_when_dayOffOverrideHasNoConflicts() throws Exception {
            SeededMaster master = seedIndependentMaster();
            addWindows(master.masterId(), master.user(), iv(10, 0, 12, 0));

            ResponseEntity<String> response = putOverride(master.masterId(), master.user(),
                    new ScheduleOverrideRequest(FUTURE_DATE, ScheduleExceptionKind.DAY_OFF, List.of()));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(extrasRows(master.masterId())).isZero();
        }

        @Test
        @DisplayName("override preview for DAY_OFF lists the booking inside extras")
        void should_listBookingInsideExtras_when_previewingDayOff() throws Exception {
            Stranded s = masterWithBookingInsideExtras();

            ResponseEntity<String> preview = exchange(HttpMethod.POST,
                    "/" + s.master().masterId() + "/overrides/conflicts", s.master().user(),
                    Map.of("from", FUTURE_DATE.toString(), "to", FUTURE_DATE.toString(), "kind", "DAY_OFF"));

            assertThat(preview.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(data(preview).path("totalCount").asInt()).isEqualTo(1);
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Extras survive base writes
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("template / override / range writes never touch extras (SCH-47, SCH-D11)")
    class ExtrasSurviveBaseWrites {

        @Test
        @DisplayName("template POST and PUT, CUSTOM_HOURS override PUT and override DELETE leave the rows identical")
        void should_leaveExtrasIdentical_when_baseIsWritten() throws Exception {
            SeededMaster master = seedIndependentMaster();
            UUID id = master.masterId();
            addWindows(id, master.user(), iv(18, 0, 19, 30));
            String before = storedWindows(id).toString();
            String rowBefore = jdbcTemplate.queryForObject(
                    "SELECT id || '/' || mode || '/' || updated_at FROM schedule_extra_hours WHERE master_id = ?",
                    String.class, id);

            assertThat(postTemplate(id, master.user(), iv(9, 0, 18, 0)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
            UUID scheduleId = jdbcTemplate.queryForObject(
                    "SELECT id FROM weekly_schedules WHERE master_id = ?", UUID.class, id);
            assertThat(exchange(HttpMethod.PUT, "/" + id + "/weekly-schedules/" + scheduleId, master.user(),
                    new WeeklyScheduleRequest(FUTURE_DATE, null, List.of(new WeeklyScheduleDayRequest(
                            FUTURE_DATE.getDayOfWeek().getValue(), List.of(iv(8, 0, 17, 0)))))).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            assertThat(putOverride(id, master.user(), new ScheduleOverrideRequest(
                    FUTURE_DATE, ScheduleExceptionKind.CUSTOM_HOURS, List.of(iv(10, 0, 12, 0)))).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            assertThat(exchange(HttpMethod.DELETE, "/" + id + "/overrides/" + FUTURE_DATE, master.user(), null)
                    .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

            assertThat(storedWindows(id).toString()).isEqualTo(before);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT id || '/' || mode || '/' || updated_at FROM schedule_extra_hours WHERE master_id = ?",
                    String.class, id)).isEqualTo(rowBefore);
        }
    }
}
