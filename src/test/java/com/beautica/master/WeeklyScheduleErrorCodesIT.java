package com.beautica.master;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.common.TimeZones;
import com.beautica.support.ParityRequestId;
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

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B582 (SCH-54) — a rejected weekly-template write answers 400 with {@code data.code} over the REAL HTTP
 * stack. Codes reachable via POST and PUT {@code /weekly-schedules}; the authz gate runs before any code is
 * produced; override and extra-hours 400 bodies keep their pre-B582 generic shape byte-for-byte.
 *
 * <p>Bodies are {@link Map}s serialised by the application {@link ObjectMapper} so every wire key is literal.
 */
@DisplayName("B582 weekly-schedule error codes — HTTP contract (full stack, real Postgres)")
class WeeklyScheduleErrorCodesIT extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/masters";
    private static final String GENERIC_MESSAGE = "Invalid request";

    /** Mirrors the production clock zone: {@code ScheduleDateMath.today()} is Kyiv-based. */
    private static final LocalDate TODAY = LocalDate.now(TimeZones.KYIV);

    /**
     * The pre-B582 body of every genericised 400 ({@code handleBusiness}), with the request id pinned by
     * {@link ParityRequestId}. Captured from the unchanged handler; override and extras paths must still match.
     */
    private static final String PRE_B582_GENERIC_400 =
            "{\"success\":false,\"data\":null,\"message\":\"Invalid request\",\"requestId\":\""
                    + ParityRequestId.VALUE + "\"}";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private ObjectMapper objectMapper;

    // ── fixtures ───────────────────────────────────────────────────────────────────────

    private record Actor(UUID userId, String email, Role role) {
    }

    private record Master(UUID masterId, Actor user) {
    }

    private Actor seedUser(Role role) {
        UUID userId = UUID.randomUUID();
        String email = role.name().toLowerCase() + "-wsec-" + userId + "@beautica.test";
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, first_name, last_name, "
                        + "is_active, email_verified) VALUES (?, ?, 'x', ?, 'Fn', 'Ln', true, true)",
                userId, email, role.name());
        return new Actor(userId, email, role);
    }

    private Master seedIndependentMaster() {
        Actor user = seedUser(Role.INDEPENDENT_MASTER);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, master_type, review_count, is_active, "
                + "created_at, updated_at) VALUES (?, ?, 'INDEPENDENT_MASTER', 0, true, NOW(), NOW())",
                masterId, user.userId());
        return new Master(masterId, user);
    }

    /** A salon (owned by the returned owner) with one invited salon master. */
    private record SalonWithMaster(Actor owner, Master master) {
    }

    private SalonWithMaster seedSalonWithMaster() {
        Actor owner = seedUser(Role.SALON_OWNER);
        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO salons (id, owner_id, name, is_active, created_at, updated_at, city_id) "
                        + "VALUES (?, ?, ?, true, NOW(), NOW(), ?)",
                salonId, owner.userId(), "WSEC salon " + salonId, testCityId());
        Actor masterUser = seedUser(Role.SALON_MASTER);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, review_count, is_active, "
                + "created_at, updated_at) VALUES (?, ?, ?, 'SALON_MASTER', 0, true, NOW(), NOW())",
                masterId, masterUser.userId(), salonId);
        return new SalonWithMaster(owner, new Master(masterId, masterUser));
    }

    private Actor seedOtherSalonOwner() {
        return seedSalonWithMaster().owner();
    }

    private HttpHeaders auth(Actor actor) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwtTokenProvider.generateAccessToken(actor.userId(), actor.email(), actor.role()));
        headers.setContentType(MediaType.APPLICATION_JSON);
        return ParityRequestId.on(headers);
    }

    private ResponseEntity<String> send(HttpMethod method, String path, Actor actor, Object body)
            throws Exception {
        String json = body == null ? null : objectMapper.writeValueAsString(body);
        return restTemplate.exchange(BASE + path, method, new HttpEntity<>(json, auth(actor)), String.class);
    }

    private ResponseEntity<String> post(Master master, Actor actor, Object body) throws Exception {
        return send(HttpMethod.POST, "/" + master.masterId() + "/weekly-schedules", actor, body);
    }

    private ResponseEntity<String> put(Master master, UUID scheduleId, Actor actor, Object body)
            throws Exception {
        return send(HttpMethod.PUT, "/" + master.masterId() + "/weekly-schedules/" + scheduleId, actor, body);
    }

    // ── bodies ─────────────────────────────────────────────────────────────────────────

    private static Map<String, Object> interval(String start, String end) {
        Map<String, Object> interval = new LinkedHashMap<>();
        interval.put("startTime", start);
        interval.put("endTime", end);
        return interval;
    }

    private static Map<String, Object> day(List<Map<String, Object>> intervals) {
        Map<String, Object> day = new LinkedHashMap<>();
        day.put("dayOfWeek", 1);
        day.put("mode", "INTERVAL");
        day.put("intervals", intervals);
        return day;
    }

    private static Map<String, Object> validDay() {
        return day(List.of(interval("09:00:00", "18:00:00")));
    }

    private static Map<String, Object> body(LocalDate from, LocalDate to, Map<String, Object> day) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("validFrom", from.toString());
        body.put("validTo", to == null ? null : to.toString());
        body.put("days", List.of(day));
        return body;
    }

    private static Map<String, Object> validBody(LocalDate from, LocalDate to) {
        return body(from, to, validDay());
    }

    /** Intervals 10-12 and 11-13 on one day: rejected by the day validator. */
    private static Map<String, Object> dayInvalidBody() {
        return body(TODAY.plusDays(30), TODAY.plusDays(60), day(List.of(
                interval("10:00:00", "12:00:00"), interval("11:00:00", "13:00:00"))));
    }

    private static Map<String, Object> startPastBody() {
        return validBody(TODAY.minusDays(3), TODAY.plusDays(60));
    }

    private static Map<String, Object> endTooFarBody() {
        return validBody(TODAY.plusDays(30), TODAY.plusYears(2).plusDays(45));
    }

    private static Map<String, Object> invertedBody() {
        return validBody(TODAY.plusDays(60), TODAY.plusDays(40));
    }

    /** Creates a schedule over {@code [from, to]} via the API and returns its id. */
    private UUID createSchedule(Master master, LocalDate from, LocalDate to) throws Exception {
        return createSchedule(master, master.user(), from, to);
    }

    private UUID createSchedule(Master master, Actor writer, LocalDate from, LocalDate to) throws Exception {
        ResponseEntity<String> created = post(master, writer, validBody(from, to));
        assertThat(created.getStatusCode())
                .as("fixture schedule must be created, body=%s", created.getBody())
                .isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(objectMapper.readTree(created.getBody()).path("data").path("id").asText());
    }

    // ── assertions ─────────────────────────────────────────────────────────────────────

    private void assertCoded400(ResponseEntity<String> response, String expectedCode, String... leakedValues)
            throws Exception {
        assertThat(response.getStatusCode())
                .as("status, body=%s", response.getBody())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        JsonNode expected = objectMapper.readTree("{\"success\":false,\"data\":{\"code\":\"" + expectedCode
                + "\"},\"message\":\"" + GENERIC_MESSAGE + "\",\"requestId\":\"" + ParityRequestId.VALUE + "\"}");
        assertThat(objectMapper.readTree(response.getBody()))
                .as("whole body must be exactly {success,data:{code},message,requestId}, actual=%s",
                        response.getBody())
                .isEqualTo(expected);
        for (String leaked : leakedValues) {
            assertThat(response.getBody()).as("body must not echo a bound value").doesNotContain(leaked);
        }
        assertThat(response.getBody()).as("no date of any shape").doesNotContainPattern("\\d{4}-\\d{2}-\\d{2}");
    }

    private void assertForbiddenWithoutCode(ResponseEntity<String> response) throws Exception {
        assertThat(response.getStatusCode())
                .as("status, body=%s", response.getBody())
                .isEqualTo(HttpStatus.FORBIDDEN);
        String raw = response.getBody() == null ? "" : response.getBody();
        assertThat(raw).as("a 403 must never carry a schedule code, body=%s", raw).doesNotContain("SCHEDULE_");
        if (!raw.isBlank()) {
            assertThat(objectMapper.readTree(raw).path("data").has("code"))
                    .as("no data.code on 403, body=%s", raw).isFalse();
        }
    }

    private int scheduleCount(UUID masterId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM weekly_schedules WHERE master_id = ?", Integer.class, masterId);
        return count == null ? 0 : count;
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // POST
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("POST /weekly-schedules")
    class Post {

        @Test
        @DisplayName("past validFrom -> 400 SCHEDULE_RANGE_START_PAST, no date echoed")
        void should_answerStartPast_when_validFromIsInThePast() throws Exception {
            Master master = seedIndependentMaster();

            ResponseEntity<String> response = post(master, master.user(), startPastBody());

            assertCoded400(response, "SCHEDULE_RANGE_START_PAST", TODAY.minusDays(3).toString());
            assertThat(scheduleCount(master.masterId())).isZero();
        }

        @Test
        @DisplayName("validTo beyond two years -> 400 SCHEDULE_RANGE_END_TOO_FAR, no bound echoed")
        void should_answerEndTooFar_when_validToExceedsTwoYears() throws Exception {
            Master master = seedIndependentMaster();

            ResponseEntity<String> response = post(master, master.user(), endTooFarBody());

            assertCoded400(response, "SCHEDULE_RANGE_END_TOO_FAR",
                    TODAY.plusYears(2).plusDays(45).toString(), TODAY.plusYears(2).toString());
            assertThat(scheduleCount(master.masterId())).isZero();
        }

        @Test
        @DisplayName("validFrom after validTo -> 400 SCHEDULE_RANGE_INVERTED, no date echoed")
        void should_answerInverted_when_validFromIsAfterValidTo() throws Exception {
            Master master = seedIndependentMaster();

            ResponseEntity<String> response = post(master, master.user(), invertedBody());

            assertCoded400(response, "SCHEDULE_RANGE_INVERTED", TODAY.plusDays(60).toString(), TODAY.plusDays(40).toString());
            assertThat(scheduleCount(master.masterId())).isZero();
        }

        @Test
        @DisplayName("overlapping an existing window -> 400 SCHEDULE_WINDOW_OVERLAP, no start date echoed")
        void should_answerWindowOverlap_when_rangeOverlapsExistingWindow() throws Exception {
            Master master = seedIndependentMaster();
            createSchedule(master, TODAY.plusDays(30), TODAY.plusDays(60));

            ResponseEntity<String> response = post(master, master.user(),
                    validBody(TODAY.plusDays(50), TODAY.plusDays(80)));

            assertCoded400(response, "SCHEDULE_WINDOW_OVERLAP",
                    TODAY.plusDays(30).toString(), TODAY.plusDays(50).toString());
            assertThat(scheduleCount(master.masterId())).isEqualTo(1);
        }

        @Test
        @DisplayName("overlapping intervals within a day -> 400 SCHEDULE_DAY_INVALID, no rule text echoed")
        void should_answerDayInvalid_when_intervalsOverlapWithinDay() throws Exception {
            Master master = seedIndependentMaster();

            ResponseEntity<String> response = post(master, master.user(), dayInvalidBody());

            assertCoded400(response, "SCHEDULE_DAY_INVALID", "must not overlap", "Intervals");
            assertThat(scheduleCount(master.masterId())).isZero();
        }

        @Test
        @DisplayName("working window excluding an interval -> 400 SCHEDULE_DAY_INVALID")
        void should_answerDayInvalid_when_windowDoesNotContainIntervals() throws Exception {
            Master master = seedIndependentMaster();
            Map<String, Object> narrow = day(List.of(interval("10:00:00", "18:00:00")));
            narrow.put("windowStart", "11:00:00");
            narrow.put("windowEnd", "18:00:00");

            ResponseEntity<String> response = post(master, master.user(),
                    body(TODAY.plusDays(30), TODAY.plusDays(60), narrow));

            assertCoded400(response, "SCHEDULE_DAY_INVALID", "window");
        }

        @Test
        @DisplayName("Bean Validation failure (missing validFrom) keeps the errors-map shape, no data.code")
        void should_notCarryCode_when_requestFailsBeanValidation() throws Exception {
            Master master = seedIndependentMaster();
            Map<String, Object> noFrom = validBody(TODAY.plusDays(30), TODAY.plusDays(60));
            noFrom.remove("validFrom");

            ResponseEntity<String> response = post(master, master.user(), noFrom);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            JsonNode envelope = objectMapper.readTree(response.getBody());
            assertThat(envelope.path("data").has("code"))
                    .as("validation 400 must not carry a schedule code, body=%s", response.getBody()).isFalse();
            assertThat(envelope.path("errors").isEmpty())
                    .as("field errors still present, body=%s", response.getBody()).isFalse();
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // PUT
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("PUT /weekly-schedules/{id}")
    class Put {

        @Test
        @DisplayName("past validFrom -> 400 SCHEDULE_RANGE_START_PAST")
        void should_answerStartPast_when_updatingToPastStart() throws Exception {
            Master master = seedIndependentMaster();
            UUID id = createSchedule(master, TODAY.plusDays(30), TODAY.plusDays(60));

            ResponseEntity<String> response = put(master, id, master.user(), startPastBody());

            assertCoded400(response, "SCHEDULE_RANGE_START_PAST", TODAY.minusDays(3).toString());
        }

        @Test
        @DisplayName("validTo beyond two years -> 400 SCHEDULE_RANGE_END_TOO_FAR")
        void should_answerEndTooFar_when_updatingToFarEnd() throws Exception {
            Master master = seedIndependentMaster();
            UUID id = createSchedule(master, TODAY.plusDays(30), TODAY.plusDays(60));

            ResponseEntity<String> response = put(master, id, master.user(), endTooFarBody());

            assertCoded400(response, "SCHEDULE_RANGE_END_TOO_FAR", TODAY.plusYears(2).plusDays(45).toString());
        }

        @Test
        @DisplayName("validFrom after validTo -> 400 SCHEDULE_RANGE_INVERTED")
        void should_answerInverted_when_updatingToInvertedRange() throws Exception {
            Master master = seedIndependentMaster();
            UUID id = createSchedule(master, TODAY.plusDays(30), TODAY.plusDays(60));

            ResponseEntity<String> response = put(master, id, master.user(), invertedBody());

            assertCoded400(response, "SCHEDULE_RANGE_INVERTED", TODAY.plusDays(60).toString(), TODAY.plusDays(40).toString());
        }

        @Test
        @DisplayName("moving into a sibling window -> 400 SCHEDULE_WINDOW_OVERLAP; own old range does not count")
        void should_answerWindowOverlap_when_updatingIntoSiblingWindow() throws Exception {
            Master master = seedIndependentMaster();
            createSchedule(master, TODAY.plusDays(30), TODAY.plusDays(60));
            UUID second = createSchedule(master, TODAY.plusDays(90), TODAY.plusDays(120));

            ResponseEntity<String> overlapping = put(master, second, master.user(),
                    validBody(TODAY.plusDays(50), TODAY.plusDays(120)));
            ResponseEntity<String> ownRangeOnly = put(master, second, master.user(),
                    validBody(TODAY.plusDays(95), TODAY.plusDays(125)));

            assertCoded400(overlapping, "SCHEDULE_WINDOW_OVERLAP", TODAY.plusDays(30).toString());
            assertThat(ownRangeOnly.getStatusCode())
                    .as("overlap with itself is not a conflict, body=%s", ownRangeOnly.getBody())
                    .isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("overlapping intervals within a day -> 400 SCHEDULE_DAY_INVALID")
        void should_answerDayInvalid_when_updatingWithOverlappingIntervals() throws Exception {
            Master master = seedIndependentMaster();
            UUID id = createSchedule(master, TODAY.plusDays(30), TODAY.plusDays(60));

            ResponseEntity<String> response = put(master, id, master.user(), dayInvalidBody());

            assertCoded400(response, "SCHEDULE_DAY_INVALID", "must not overlap");
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Authz runs first
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("authorization precedes validation — no code for a caller who may not write")
    class AuthzOrdering {

        @Test
        @DisplayName("another independent master POSTing an overlapping body -> 403, no code")
        void should_answer403WithoutCode_when_foreignMasterSendsOverlappingBody() throws Exception {
            Master victim = seedIndependentMaster();
            Master attacker = seedIndependentMaster();
            createSchedule(victim, TODAY.plusDays(30), TODAY.plusDays(60));

            ResponseEntity<String> response = post(victim, attacker.user(),
                    validBody(TODAY.plusDays(40), TODAY.plusDays(70)));

            assertForbiddenWithoutCode(response);
            assertThat(scheduleCount(victim.masterId())).isEqualTo(1);
        }

        @Test
        @DisplayName("another independent master POSTing a too-far/day-invalid body -> 403, no code")
        void should_answer403WithoutCode_when_foreignMasterSendsInvalidBodies() throws Exception {
            Master victim = seedIndependentMaster();
            Master attacker = seedIndependentMaster();

            // startPast/inverted bodies are rejected by @Valid (400, no code) before @PreAuthorize runs — not
            // service-reachable, so not part of this ordering check.
            assertForbiddenWithoutCode(post(victim, attacker.user(), endTooFarBody()));
            assertForbiddenWithoutCode(post(victim, attacker.user(), dayInvalidBody()));
            assertThat(scheduleCount(victim.masterId())).isZero();
        }

        @Test
        @DisplayName("another independent master PUTting an overlapping body -> 403, no code, schedule unchanged")
        void should_answer403WithoutCode_when_foreignMasterPutsOverlappingBody() throws Exception {
            Master victim = seedIndependentMaster();
            Master attacker = seedIndependentMaster();
            createSchedule(victim, TODAY.plusDays(30), TODAY.plusDays(60));
            UUID second = createSchedule(victim, TODAY.plusDays(90), TODAY.plusDays(120));

            ResponseEntity<String> response = put(victim, second, attacker.user(),
                    validBody(TODAY.plusDays(50), TODAY.plusDays(120)));

            assertForbiddenWithoutCode(response);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT valid_from FROM weekly_schedules WHERE id = ?", java.sql.Date.class, second)
                    .toLocalDate()).isEqualTo(TODAY.plusDays(90));
        }

        @Test
        @DisplayName("an owner of ANOTHER salon sending an overlapping/invalid body to a salon master -> 403, no code")
        void should_answer403WithoutCode_when_otherSalonOwnerWrites() throws Exception {
            SalonWithMaster salon = seedSalonWithMaster();
            Actor otherOwner = seedOtherSalonOwner();
            createSchedule(salon.master(), salon.owner(), TODAY.plusDays(30), TODAY.plusDays(60));
            // control: the real owner reaches service validation and gets the code
            assertCoded400(post(salon.master(), salon.owner(), endTooFarBody()), "SCHEDULE_RANGE_END_TOO_FAR");

            assertForbiddenWithoutCode(post(salon.master(), otherOwner,
                    validBody(TODAY.plusDays(40), TODAY.plusDays(70))));
            assertForbiddenWithoutCode(post(salon.master(), otherOwner, endTooFarBody()));
            assertForbiddenWithoutCode(post(salon.master(), otherOwner, dayInvalidBody()));
        }

        @Test
        @DisplayName("the salon master itself (read-only) -> 403, no code")
        void should_answer403WithoutCode_when_salonMasterWritesOwnSchedule() throws Exception {
            SalonWithMaster salon = seedSalonWithMaster();

            assertForbiddenWithoutCode(post(salon.master(), salon.master().user(), endTooFarBody()));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════
    // Parity — other 400 bodies unchanged
    // ══════════════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("parity — override and extras 400 bodies are byte-identical to the pre-B582 generic body")
    class Parity {

        @Test
        @DisplayName("override PUT whose working window excludes an interval (shared window validator) -> generic 400, byte-identical")
        void should_keepGenericBody_when_overrideWindowExcludesInterval() throws Exception {
            Master master = seedIndependentMaster();
            LocalDate far = TODAY.plusDays(30);
            Map<String, Object> override = new LinkedHashMap<>();
            override.put("date", far.toString());
            override.put("kind", "CUSTOM_HOURS");
            override.put("mode", "INTERVAL");
            override.put("intervals", List.of(interval("10:00:00", "18:00:00")));
            override.put("windowStart", "11:00:00");
            override.put("windowEnd", "18:00:00");
            override.put("cancelOverlapping", false);

            ResponseEntity<String> response =
                    send(HttpMethod.PUT, "/" + master.masterId() + "/overrides/" + far, master.user(), override);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).isEqualTo(PRE_B582_GENERIC_400);
        }

        @Test
        @DisplayName("override PUT with overlapping intervals (shared validator) -> generic 400, byte-identical")
        void should_keepGenericBody_when_overrideIntervalsOverlap() throws Exception {
            Master master = seedIndependentMaster();
            LocalDate date = TODAY.plusDays(30);
            Map<String, Object> override = new LinkedHashMap<>();
            override.put("date", date.toString());
            override.put("kind", "CUSTOM_HOURS");
            override.put("mode", "INTERVAL");
            override.put("intervals", List.of(interval("10:00:00", "12:00:00"), interval("11:00:00", "13:00:00")));
            override.put("cancelOverlapping", false);

            ResponseEntity<String> response =
                    send(HttpMethod.PUT, "/" + master.masterId() + "/overrides/" + date, master.user(), override);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).isEqualTo(PRE_B582_GENERIC_400);
        }

        @Test
        @DisplayName("override PUT for a past date -> current behaviour: DTO-layer errors-map 400, no data.code")
        void should_rejectWithoutCode_when_overrideDateIsInThePast() throws Exception {
            Master master = seedIndependentMaster();
            LocalDate past = TODAY.minusDays(1);

            ResponseEntity<String> response = send(HttpMethod.PUT,
                    "/" + master.masterId() + "/overrides/" + past, master.user(), dayOffOverride(past));

            assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
            JsonNode envelope = objectMapper.readTree(response.getBody());
            assertThat(envelope.path("data").has("code")).as("body=%s", response.getBody()).isFalse();
            assertThat(response.getBody()).doesNotContain("SCHEDULE_");
        }

        @Test
        @DisplayName("override PUT beyond the two-year cap -> current behaviour: accepted (200), cap not enforced")
        void should_accept_when_overrideDateIsBeyondTwoYearCap() throws Exception {
            Master master = seedIndependentMaster();
            LocalDate beyond = TODAY.plusYears(2).plusDays(45);

            ResponseEntity<String> response = send(HttpMethod.PUT,
                    "/" + master.masterId() + "/overrides/" + beyond, master.user(), dayOffOverride(beyond));

            assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        }

        private Map<String, Object> dayOffOverride(LocalDate date) {
            Map<String, Object> override = new LinkedHashMap<>();
            override.put("date", date.toString());
            override.put("kind", "DAY_OFF");
            override.put("cancelOverlapping", false);
            return override;
        }

        @Test
        @DisplayName("extra-hours add for a past date -> generic 400, byte-identical, no data.code")
        void should_keepGenericBody_when_extraHoursDateIsInThePast() throws Exception {
            Master master = seedIndependentMaster();
            LocalDate past = TODAY.minusDays(1);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("mode", "INTERVAL");
            extra.put("intervals", List.of(interval("10:00:00", "11:00:00")));

            ResponseEntity<String> response = send(HttpMethod.POST,
                    "/" + master.masterId() + "/extra-hours/" + past + "/add", master.user(), extra);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).isEqualTo(PRE_B582_GENERIC_400);
        }

        @Test
        @DisplayName("extra-hours add shorter than 15 minutes -> generic 400, byte-identical")
        void should_keepGenericBody_when_extraHoursWindowIsTooShort() throws Exception {
            Master master = seedIndependentMaster();
            LocalDate date = TODAY.plusDays(30);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("mode", "INTERVAL");
            extra.put("intervals", List.of(interval("10:00:00", "10:10:00")));

            ResponseEntity<String> response = send(HttpMethod.POST,
                    "/" + master.masterId() + "/extra-hours/" + date + "/add", master.user(), extra);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).isEqualTo(PRE_B582_GENERIC_400);
        }
    }
}
