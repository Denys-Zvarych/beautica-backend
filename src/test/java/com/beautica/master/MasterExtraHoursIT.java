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
import com.beautica.support.SlotResponses;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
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

    @Autowired
    private LoadingCache<String, Bucket> scheduleOverrideDeclineBudgetBuckets;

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

    // ══════════════════════════════════════════════════════════════════════════════════
    // B587 — replaceExtraHours
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("override replaceExtraHours (B587)")
    class ReplaceExtraHours {

        private Map<String, Object> editBody(boolean cancel, Boolean replace, int fromH, int toH) {
            Map<String, Object> body = new java.util.HashMap<>();
            body.put("date", FUTURE_DATE.toString());
            body.put("kind", "CUSTOM_HOURS");
            body.put("intervals", List.of(Map.of("startTime", LocalTime.of(fromH, 0).toString(),
                    "endTime", LocalTime.of(toH, 0).toString())));
            body.put("cancelOverlapping", cancel);
            if (replace != null) {
                body.put("replaceExtraHours", replace);
            }
            return body;
        }

        private ResponseEntity<String> putEdit(SeededMaster m, Map<String, Object> body) throws Exception {
            return exchange(HttpMethod.PUT, "/" + m.masterId() + "/overrides/" + FUTURE_DATE, m.user(), body);
        }

        private ResponseEntity<String> previewEdit(SeededMaster m, LocalDate to, Boolean replace) throws Exception {
            Map<String, Object> body = new java.util.HashMap<>();
            body.put("from", FUTURE_DATE.toString());
            body.put("to", to.toString());
            body.put("kind", "CUSTOM_HOURS");
            body.put("intervals", List.of(Map.of("startTime", "12:00:00", "endTime", "20:00:00")));
            if (replace != null) {
                body.put("replaceExtraHours", replace);
            }
            return exchange(HttpMethod.POST, "/" + m.masterId() + "/overrides/conflicts", m.user(), body);
        }

        /** Base 10-14, extras 18-20, bookings 11:00 (base) and 19:00 (extras). */
        private SeededMaster seed(UUID[] bookings) throws Exception {
            SeededMaster master = seedIndependentMaster();
            postTemplate(master.masterId(), master.user(), iv(10, 0, 14, 0));
            addWindows(master.masterId(), master.user(), iv(18, 0, 20, 0));
            Actor client = seedUser(Role.CLIENT);
            UUID service = createMasterService(master, "Manicure");
            bookings[0] = insertConfirmedBooking(client.userId(), master.masterId(), service,
                    kyiv(LocalTime.of(11, 0)), kyiv(LocalTime.of(12, 0)));
            bookings[1] = insertConfirmedBooking(client.userId(), master.masterId(), service,
                    kyiv(LocalTime.of(19, 0)), kyiv(LocalTime.of(19, 30)));
            return master;
        }

        @Test
        @DisplayName("preview with flag lists only the booking outside the edited hours; without flag lists none")
        void should_judgeAgainstEditedHoursAlone_when_previewingWithFlag() throws Exception {
            UUID[] b = new UUID[2];
            SeededMaster m = seed(b);

            JsonNode withFlag = data(previewEdit(m, FUTURE_DATE, true));
            JsonNode withoutFlag = data(previewEdit(m, FUTURE_DATE, null));

            assertThat(withFlag.path("totalCount").asInt()).isEqualTo(1);
            assertThat(withFlag.path("conflicts").get(0).path("bookingId").asText()).isEqualTo(b[0].toString());
            assertThat(withoutFlag.path("totalCount").asInt()).as("flag absent: 11:00 in base is stranded, "
                    + "19:00 stays covered by extras").isEqualTo(1);
            assertThat(extrasRows(m.masterId())).as("preview writes nothing").isEqualTo(1);
        }

        @Test
        @DisplayName("preview with flag lists a booking in removed base and one in removed extras, once each")
        void should_listBothRemovedTimes_onceEach_when_previewingWithFlag() throws Exception {
            UUID[] b = new UUID[2];
            SeededMaster m = seed(b);
            Map<String, Object> body = new java.util.HashMap<>();
            body.put("from", FUTURE_DATE.toString());
            body.put("to", FUTURE_DATE.toString());
            body.put("kind", "CUSTOM_HOURS");
            body.put("intervals", List.of(Map.of("startTime", "13:00:00", "endTime", "14:00:00")));
            body.put("replaceExtraHours", true);

            JsonNode result = data(exchange(HttpMethod.POST, "/" + m.masterId() + "/overrides/conflicts",
                    m.user(), body));

            assertThat(result.path("totalCount").asInt()).isEqualTo(2);
        }

        @Test
        @DisplayName("preview with flag over a range answers 400")
        void should_answer400_when_previewingRangeWithFlag() throws Exception {
            SeededMaster m = seedIndependentMaster();

            assertThat(previewEdit(m, FUTURE_DATE.plusDays(1), true).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }

        @Test
        @DisplayName("PUT with flag: 409 without consent leaves rows; with consent declines 11:00, keeps 19:00, deletes extras")
        void should_replaceDayAtomically_when_flagTrue() throws Exception {
            UUID[] b = new UUID[2];
            SeededMaster m = seed(b);

            ResponseEntity<String> rejected = putEdit(m, editBody(false, true, 12, 20));

            assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(extrasRows(m.masterId())).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM schedule_exceptions WHERE master_id = ?",
                    Long.class, m.masterId())).isZero();

            ResponseEntity<String> ok = putEdit(m, editBody(true, true, 12, 20));

            assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(bookingStatus(b[0])).isEqualTo("DECLINED");
            assertThat(jdbcTemplate.queryForObject("SELECT cancellation_reason FROM bookings WHERE id = ?",
                    String.class, b[0])).isEqualTo("PROVIDER_UNAVAILABLE");
            assertThat(bookingStatus(b[1])).isEqualTo("CONFIRMED");
            assertThat(extrasRows(m.masterId())).isZero();
            assertThat(effectiveDay(m.masterId(), m.user()).path("extra").isNull()).isTrue();
        }

        @Test
        @DisplayName("PUT without flag keeps the extras (byte-identical to before)")
        void should_keepExtras_when_flagAbsent() throws Exception {
            UUID[] b = new UUID[2];
            SeededMaster m = seed(b);

            ResponseEntity<String> response = putEdit(m, editBody(true, null, 10, 14));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(storedWindows(m.masterId())).containsExactly("18:00:00-20:00:00");
            assertThat(bookingStatus(b[1])).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("re-preview: a booking created in removed extra time after a clean preview -> PUT 409 lists it")
        void should_answer409_when_bookingAppearsInRemovedExtrasAfterPreview() throws Exception {
            SeededMaster m = seedIndependentMaster();
            postTemplate(m.masterId(), m.user(), iv(10, 0, 14, 0));
            addWindows(m.masterId(), m.user(), iv(18, 0, 20, 0));
            assertThat(data(previewEdit(m, FUTURE_DATE, true)).path("totalCount").asInt()).isZero();
            Actor client = seedUser(Role.CLIENT);
            insertConfirmedBooking(client.userId(), m.masterId(), createMasterService(m, "Manicure"),
                    kyiv(LocalTime.of(19, 0)), kyiv(LocalTime.of(19, 30)));

            ResponseEntity<String> response = putEdit(m, editBody(false, true, 12, 16));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(extrasRows(m.masterId())).isEqualTo(1);
        }

        @Test
        @DisplayName("DAY_OFF with flag is a plain DAY_OFF: extras removed")
        void should_behaveAsPlainDayOff_when_flagOnDayOff() throws Exception {
            SeededMaster m = seedIndependentMaster();
            addWindows(m.masterId(), m.user(), iv(18, 0, 20, 0));
            Map<String, Object> body = new java.util.HashMap<>();
            body.put("date", FUTURE_DATE.toString());
            body.put("kind", "DAY_OFF");
            body.put("replaceExtraHours", true);

            ResponseEntity<String> response = putEdit(m, body);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(extrasRows(m.masterId())).isZero();
        }

        @Test
        @DisplayName("flag with no extras behaves as without the flag")
        void should_writeNormally_when_flagTrueAndNoExtras() throws Exception {
            SeededMaster m = seedIndependentMaster();

            ResponseEntity<String> response = putEdit(m, editBody(false, true, 10, 14));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(extrasRows(m.masterId())).isZero();
        }

        @Test
        @DisplayName("weekly-schedules POST with replaceExtraHours in the body ignores it: extras untouched")
        void should_ignoreFlag_when_templateWritten() throws Exception {
            SeededMaster m = seedIndependentMaster();
            addWindows(m.masterId(), m.user(), iv(18, 0, 20, 0));
            Map<String, Object> body = objectMapper.convertValue(new WeeklyScheduleRequest(FUTURE_DATE, null,
                    List.of(new WeeklyScheduleDayRequest(FUTURE_DATE.getDayOfWeek().getValue(),
                            List.of(iv(9, 0, 18, 0))))), new com.fasterxml.jackson.core.type.TypeReference<>() {});
            body.put("replaceExtraHours", true);

            ResponseEntity<String> response = exchange(HttpMethod.POST, "/" + m.masterId() + "/weekly-schedules",
                    m.user(), body);

            assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
            assertThat(storedWindows(m.masterId())).containsExactly("18:00:00-20:00:00");
        }

        @Test
        @DisplayName("replace PUT concurrent with /add on the same date ends in a serial state, no 500")
        void should_endSerial_when_replaceRacesAdd() throws Exception {
            SeededMaster m = seedIndependentMaster();
            addWindows(m.masterId(), m.user(), iv(18, 0, 20, 0));
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var replace = pool.submit(() -> {
                    start.await();
                    return putEdit(m, editBody(true, true, 12, 16)).getStatusCode().value();
                });
                var add = pool.submit(() -> {
                    start.await();
                    return addWindows(m.masterId(), m.user(), iv(21, 0, 22, 0)).getStatusCode().value();
                });
                start.countDown();

                assertThat(replace.get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(200);
                assertThat(add.get(30, java.util.concurrent.TimeUnit.SECONDS)).isLessThan(500);
            } finally {
                pool.shutdownNow();
            }

            assertThat(storedWindows(m.masterId())).isIn(List.<String>of(), List.of("21:00:00-22:00:00"));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // B587 QA — flag-specific regression guards (authz, caps, budget, slots, outbox, template PUT)
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("override replaceExtraHours (B587) — guards")
    class ReplaceExtraHoursGuards {

        private Map<String, Object> editBody(boolean cancel, int fromH, int toH) {
            Map<String, Object> body = new java.util.HashMap<>();
            body.put("date", FUTURE_DATE.toString());
            body.put("kind", "CUSTOM_HOURS");
            body.put("intervals", List.of(Map.of("startTime", LocalTime.of(fromH, 0).toString(),
                    "endTime", LocalTime.of(toH, 0).toString())));
            body.put("cancelOverlapping", cancel);
            body.put("replaceExtraHours", true);
            return body;
        }

        private ResponseEntity<String> putEdit(UUID masterId, Actor actor, Map<String, Object> body)
                throws Exception {
            return exchange(HttpMethod.PUT, "/" + masterId + "/overrides/" + FUTURE_DATE, actor, body);
        }

        private long overrideRows(UUID masterId) {
            return jdbcTemplate.queryForObject("SELECT count(*) FROM schedule_exceptions WHERE master_id = ?",
                    Long.class, masterId);
        }

        private List<Integer> slotHours(SeededMaster m, UUID masterServiceId) throws Exception {
            ResponseEntity<String> response = exchange(HttpMethod.GET, "/" + m.masterId() + "/slots?date="
                    + FUTURE_DATE + "&serviceId=" + masterServiceId, m.user(), null);
            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
            return SlotResponses.startsAt(data(response)).stream()
                    .map(start -> start.withZoneSameInstant(TimeZones.KYIV).getHour())
                    .toList();
        }

        private SeededMaster withExtrasHoldingBookings() throws Exception {
            SeededMaster m = seedIndependentMaster();
            postTemplate(m.masterId(), m.user(), iv(10, 0, 14, 0));
            addWindows(m.masterId(), m.user(), iv(18, 0, 20, 0));
            return m;
        }

        @Test
        @DisplayName("SALON_MASTER sending the flag on his own schedule -> 403, extras and overrides untouched")
        void should_answer403_when_salonMasterSendsFlag() throws Exception {
            SeededSalon salon = seedSalon();
            SeededMaster staff = seedSalonMaster(salon, Role.SALON_MASTER, "SALON_MASTER", null);
            addWindows(staff.masterId(), salon.owner(), iv(18, 0, 20, 0));

            ResponseEntity<String> response = putEdit(staff.masterId(), staff.user(), editBody(true, 12, 16));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(storedWindows(staff.masterId())).containsExactly("18:00:00-20:00:00");
            assertThat(overrideRows(staff.masterId())).isZero();
        }

        @Test
        @DisplayName("owner/admin of ANOTHER salon sending the flag (write and preview) -> 403, nothing changes")
        void should_answer403_when_otherSalonManagerSendsFlag() throws Exception {
            SeededSalon salon = seedSalon();
            SeededSalon other = seedSalon();
            SeededMaster staff = seedSalonMaster(salon, Role.SALON_MASTER, "SALON_MASTER", null);
            addWindows(staff.masterId(), salon.owner(), iv(18, 0, 20, 0));
            Map<String, Object> preview = new java.util.HashMap<>();
            preview.put("from", FUTURE_DATE.toString());
            preview.put("to", FUTURE_DATE.toString());
            preview.put("kind", "CUSTOM_HOURS");
            preview.put("intervals", List.of(Map.of("startTime", "12:00:00", "endTime", "16:00:00")));
            preview.put("replaceExtraHours", true);

            assertThat(putEdit(staff.masterId(), other.owner(), editBody(true, 12, 16)).getStatusCode())
                    .as("other owner PUT").isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(putEdit(staff.masterId(), other.admin(), editBody(true, 12, 16)).getStatusCode())
                    .as("other admin PUT").isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange(HttpMethod.POST, "/" + staff.masterId() + "/overrides/conflicts", other.admin(),
                    preview).getStatusCode()).as("other admin preview").isEqualTo(HttpStatus.FORBIDDEN);

            assertThat(storedWindows(staff.masterId())).containsExactly("18:00:00-20:00:00");
            assertThat(overrideRows(staff.masterId())).isZero();
        }

        @Test
        @DisplayName("flag with more than 100 stranded bookings -> 409 even with consent, extras and override unchanged")
        void should_rejectEvenWithConsent_when_flagAndMoreThanAHundredStranded() throws Exception {
            SeededMaster master = seedIndependentMaster();
            addWindows(master.masterId(), master.user(), iv(0, 0, 23, 55));
            Actor client = seedUser(Role.CLIENT);
            UUID masterServiceId = createMasterService(master, "Quick");
            for (int minute = 0; minute < 101; minute++) {
                insertConfirmedBooking(client.userId(), master.masterId(), masterServiceId,
                        kyiv(LocalTime.of(5, 0).plusMinutes(minute)), kyiv(LocalTime.of(5, 0).plusMinutes(minute + 1L)));
            }

            ResponseEntity<String> response = putEdit(master.masterId(), master.user(), editBody(true, 12, 20));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bookings WHERE master_id = ? AND status = 'CONFIRMED'", Long.class,
                    master.masterId())).isEqualTo(101L);
            assertThat(storedWindows(master.masterId())).containsExactly("00:00:00-23:55:00");
            assertThat(overrideRows(master.masterId())).isZero();
        }

        @Test
        @DisplayName("flag with an exhausted decline budget -> 429, nothing declined, extras and override unchanged")
        void should_answer429_when_flagAndDeclineBudgetExhausted() throws Exception {
            SeededMaster m = withExtrasHoldingBookings();
            Actor client = seedUser(Role.CLIENT);
            UUID booking = insertConfirmedBooking(client.userId(), m.masterId(), createMasterService(m, "Manicure"),
                    kyiv(LocalTime.of(11, 0)), kyiv(LocalTime.of(12, 0)));
            scheduleOverrideDeclineBudgetBuckets.get(m.user().userId().toString()).tryConsumeAsMuchAsPossible();

            ResponseEntity<String> response = putEdit(m.masterId(), m.user(), editBody(true, 12, 20));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            assertThat(response.getHeaders().getFirst("Retry-After")).isNotBlank();
            assertThat(bookingStatus(booking)).isEqualTo("CONFIRMED");
            assertThat(storedWindows(m.masterId())).containsExactly("18:00:00-20:00:00");
            assertThat(overrideRows(m.masterId())).isZero();
        }

        @Test
        @DisplayName("weekly-schedules PUT with replaceExtraHours in the body ignores it: extras untouched")
        void should_ignoreFlag_when_templatePut() throws Exception {
            SeededMaster m = seedIndependentMaster();
            UUID scheduleId = UUID.fromString(data(postTemplate(m.masterId(), m.user(), iv(9, 0, 18, 0)))
                    .path("id").asText());
            addWindows(m.masterId(), m.user(), iv(18, 0, 20, 0));
            Map<String, Object> body = objectMapper.convertValue(new WeeklyScheduleRequest(FUTURE_DATE, null,
                    List.of(new WeeklyScheduleDayRequest(FUTURE_DATE.getDayOfWeek().getValue(),
                            List.of(iv(9, 0, 17, 0))))), new com.fasterxml.jackson.core.type.TypeReference<>() {});
            body.put("replaceExtraHours", true);

            ResponseEntity<String> response = exchange(HttpMethod.PUT,
                    "/" + m.masterId() + "/weekly-schedules/" + scheduleId, m.user(), body);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(storedWindows(m.masterId())).containsExactly("18:00:00-20:00:00");
        }

        @Test
        @DisplayName("after a flag PUT: /slots show the edited day only (cache evicted) and the decline is in the outbox")
        void should_reflectEditedDayInSlots_andWriteOutbox_when_flagPutDeclines() throws Exception {
            SeededMaster m = withExtrasHoldingBookings();
            Actor client = seedUser(Role.CLIENT);
            UUID masterServiceId = createMasterService(m, "Manicure");
            UUID declined = insertConfirmedBooking(client.userId(), m.masterId(), masterServiceId,
                    kyiv(LocalTime.of(11, 0)), kyiv(LocalTime.of(12, 0)));
            assertThat(slotHours(m, masterServiceId)).as("warm cache: base + extras are bookable")
                    .contains(10, 18, 19);

            ResponseEntity<String> response = putEdit(m.masterId(), m.user(), editBody(true, 12, 16));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(slotHours(m, masterServiceId)).as("edited day 12-16 only")
                    .contains(12, 15).doesNotContain(10, 11, 16, 18, 19);
            assertThat(bookingStatus(declined)).isEqualTo("DECLINED");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM notification_outbox WHERE event_type = 'STATUS_CHANGED' AND aggregate_id = ?",
                    Long.class, declined)).isEqualTo(1L);
        }
    }
}
