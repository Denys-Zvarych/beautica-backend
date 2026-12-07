package com.beautica.master.timeblock;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.master.timeblock.repository.MasterTimeBlockRepository;
import com.beautica.support.MasterTimeBlockTestFixtures;
import com.beautica.support.ScheduleTestFixtures;
import com.beautica.support.ScheduleTestFixtures.Actor;
import com.beautica.support.ScheduleTestFixtures.SeededMaster;
import com.beautica.support.ScheduleTestFixtures.SeededSalon;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 611 (SCH-71) — role matrix of the four calendar-note endpoints over the full HTTP stack (real SpEL authz, real
 * Postgres), plus the "no public response carries a note" exposure check.
 */
@DisplayName("MasterTimeBlock endpoints — role matrix, window cap, no public exposure")
class MasterTimeBlockControllerIT extends AbstractIntegrationTest {

    private static final String SECRET_DESCRIPTION = "Таємна нотатка стоматолог";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MasterTimeBlockRepository timeBlockRepository;

    private ScheduleTestFixtures fixtures;
    private MasterTimeBlockTestFixtures noteFixtures;

    @BeforeEach
    void initFixtures() {
        noteFixtures = new MasterTimeBlockTestFixtures(timeBlockRepository);
        fixtures = new ScheduleTestFixtures(jdbcTemplate, "tb", this::testCityId, this::resolveUnusedServiceTypeId);
    }

    private HttpHeaders auth(Actor a) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(jwtTokenProvider.generateAccessToken(a.userId(), a.email(), a.role()));
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    private String body() {
        Instant from = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        return """
                {"startsAt":"%s","endsAt":"%s","description":"%s"}
                """.formatted(from, from.plus(1, ChronoUnit.HOURS), SECRET_DESCRIPTION);
    }

    private ResponseEntity<String> post(UUID masterId, Actor actor) {
        return restTemplate.exchange("/api/v1/masters/" + masterId + "/time-blocks", HttpMethod.POST,
                new HttpEntity<>(body(), auth(actor)), String.class);
    }

    private ResponseEntity<String> list(UUID masterId, Actor actor, int days) {
        Instant from = Instant.now().truncatedTo(ChronoUnit.HOURS);
        return restTemplate.exchange("/api/v1/masters/" + masterId + "/time-blocks?from=" + from
                        + "&to=" + from.plus(days, ChronoUnit.DAYS),
                HttpMethod.GET, new HttpEntity<>(auth(actor)), String.class);
    }

    private UUID seedNote(UUID masterId) {
        Instant from = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        return noteFixtures.save(masterId, from, from.plus(1, ChronoUnit.HOURS), SECRET_DESCRIPTION);
    }

    private ResponseEntity<String> postJson(UUID masterId, Actor actor, String json) {
        return restTemplate.exchange("/api/v1/masters/" + masterId + "/time-blocks", HttpMethod.POST,
                new HttpEntity<>(json, auth(actor)), String.class);
    }

    private String json(Instant from, Instant to, String description) throws Exception {
        return objectMapper.writeValueAsString(java.util.Map.of(
                "startsAt", from.toString(), "endsAt", to.toString(), "description", description));
    }

    @Test
    @DisplayName("independent master: own calendar 201, another master's 403")
    void should_allowOwnCalendarOnly_when_independentMaster() {
        SeededMaster own = fixtures.seedIndependentMaster();
        SeededMaster other = fixtures.seedIndependentMaster();

        assertThat(post(own.masterId(), own.user()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(post(other.masterId(), own.user()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(list(other.masterId(), own.user(), 7).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("salon owner and admin write a salon master's notes; another salon's owner gets 403")
    void should_allowOwnerAndAdmin_when_ownSalon() {
        SeededSalon salon = fixtures.seedSalon();
        SeededSalon foreign = fixtures.seedSalon();
        SeededMaster master = fixtures.seedSalonMaster(salon);

        assertThat(post(master.masterId(), salon.owner()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(post(master.masterId(), salon.admin()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(post(master.masterId(), foreign.owner()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(master.masterId(), foreign.admin()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("SCH-71: salon admin creates, edits and deletes notes on the owner's own master row")
    void should_allowAdminFullCrud_when_ownerOwnMasterRow() {
        SeededSalon salon = fixtures.seedSalon();
        SeededMaster ownerRow = fixtures.seedSalonMaster(salon, Role.SALON_OWNER, "SALON_OWNER", salon.owner());
        UUID noteId = seedNote(ownerRow.masterId());
        String path = "/api/v1/masters/" + ownerRow.masterId() + "/time-blocks/" + noteId;

        ResponseEntity<String> create = post(ownerRow.masterId(), salon.admin());
        ResponseEntity<String> update = restTemplate.exchange(path, HttpMethod.PUT,
                new HttpEntity<>(body(), auth(salon.admin())), String.class);
        ResponseEntity<String> delete = restTemplate.exchange(path, HttpMethod.DELETE,
                new HttpEntity<>(auth(salon.admin())), String.class);

        assertThat(create.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(update.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    @DisplayName("SCH-71: salon admin edits then deletes a note the OWNER created on the owner's own row")
    void should_letAdminEditAndDelete_when_noteCreatedByOwnerOnOwnRow() throws Exception {
        SeededSalon salon = fixtures.seedSalon();
        SeededMaster ownerRow = fixtures.seedSalonMaster(salon, Role.SALON_OWNER, "SALON_OWNER", salon.owner());
        ResponseEntity<String> created = post(ownerRow.masterId(), salon.owner());
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String noteId = objectMapper.readTree(created.getBody()).path("data").path("id").asText();
        String path = "/api/v1/masters/" + ownerRow.masterId() + "/time-blocks/" + noteId;
        Instant from = Instant.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);

        ResponseEntity<String> update = restTemplate.exchange(path, HttpMethod.PUT,
                new HttpEntity<>(json(from, from.plus(2, ChronoUnit.HOURS), "Змінено адміном"), auth(salon.admin())),
                String.class);

        assertThat(update.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(timeBlockRepository.findById(UUID.fromString(noteId)))
                .hasValueSatisfying(n -> assertThat(n.getDescription()).isEqualTo("Змінено адміном"));

        ResponseEntity<String> delete = restTemplate.exchange(path, HttpMethod.DELETE,
                new HttpEntity<>(auth(salon.admin())), String.class);

        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(timeBlockRepository.findById(UUID.fromString(noteId))).isEmpty();
    }

    @Test
    @DisplayName("SCH-71: owner keeps own row; another salon's admin and owner get 403 on it")
    void should_forbidForeignAdminAndOwner_when_ownerOwnMasterRow() {
        SeededSalon salon = fixtures.seedSalon();
        SeededSalon foreign = fixtures.seedSalon();
        SeededMaster ownerRow = fixtures.seedSalonMaster(salon, Role.SALON_OWNER, "SALON_OWNER", salon.owner());

        assertThat(post(ownerRow.masterId(), salon.owner()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(post(ownerRow.masterId(), foreign.admin()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(ownerRow.masterId(), foreign.owner()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("SCH-71: another salon's admin and owner get 403 on PUT and DELETE; the owner-row note stays unchanged")
    void should_forbidEditAndDelete_when_foreignAdminAndOwnerTargetOwnerRowNote() throws Exception {
        SeededSalon salon = fixtures.seedSalon();
        SeededSalon foreign = fixtures.seedSalon();
        SeededMaster ownerRow = fixtures.seedSalonMaster(salon, Role.SALON_OWNER, "SALON_OWNER", salon.owner());
        UUID noteId = seedNote(ownerRow.masterId());
        String path = "/api/v1/masters/" + ownerRow.masterId() + "/time-blocks/" + noteId;
        Instant from = Instant.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        String changed = json(from, from.plus(2, ChronoUnit.HOURS), "Чужа зміна");

        ResponseEntity<String> adminPut = restTemplate.exchange(path, HttpMethod.PUT,
                new HttpEntity<>(changed, auth(foreign.admin())), String.class);
        ResponseEntity<String> ownerPut = restTemplate.exchange(path, HttpMethod.PUT,
                new HttpEntity<>(changed, auth(foreign.owner())), String.class);
        ResponseEntity<String> adminDelete = restTemplate.exchange(path, HttpMethod.DELETE,
                new HttpEntity<>(auth(foreign.admin())), String.class);
        ResponseEntity<String> ownerDelete = restTemplate.exchange(path, HttpMethod.DELETE,
                new HttpEntity<>(auth(foreign.owner())), String.class);

        assertThat(List.of(adminPut, ownerPut, adminDelete, ownerDelete))
                .extracting(ResponseEntity::getStatusCode)
                .containsOnly(HttpStatus.FORBIDDEN);
        assertThat(timeBlockRepository.findById(noteId))
                .hasValueSatisfying(n -> assertThat(n.getDescription()).isEqualTo(SECRET_DESCRIPTION));
    }

    @Test
    @DisplayName("SCH-71: a salon master gets 403 on every write against the owner's own master row")
    void should_forbidSalonMaster_when_ownerOwnMasterRow() {
        SeededSalon salon = fixtures.seedSalon();
        SeededMaster ownerRow = fixtures.seedSalonMaster(salon, Role.SALON_OWNER, "SALON_OWNER", salon.owner());
        SeededMaster staff = fixtures.seedSalonMaster(salon);
        UUID noteId = seedNote(ownerRow.masterId());
        String path = "/api/v1/masters/" + ownerRow.masterId() + "/time-blocks/" + noteId;

        ResponseEntity<String> create = post(ownerRow.masterId(), staff.user());
        ResponseEntity<String> update = restTemplate.exchange(path, HttpMethod.PUT,
                new HttpEntity<>(body(), auth(staff.user())), String.class);
        ResponseEntity<String> delete = restTemplate.exchange(path, HttpMethod.DELETE,
                new HttpEntity<>(auth(staff.user())), String.class);

        assertThat(create.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(update.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("salon master: reads own notes 200, every write 403")
    void should_beReadOnly_when_salonMaster() {
        SeededSalon salon = fixtures.seedSalon();
        SeededMaster master = fixtures.seedSalonMaster(salon);
        UUID noteId = seedNote(master.masterId());
        String path = "/api/v1/masters/" + master.masterId() + "/time-blocks/" + noteId;

        ResponseEntity<String> read = list(master.masterId(), master.user(), 7);
        ResponseEntity<String> create = post(master.masterId(), master.user());
        ResponseEntity<String> update = restTemplate.exchange(path, HttpMethod.PUT,
                new HttpEntity<>(body(), auth(master.user())), String.class);
        ResponseEntity<String> delete = restTemplate.exchange(path, HttpMethod.DELETE,
                new HttpEntity<>(auth(master.user())), String.class);

        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(create.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(update.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM master_time_blocks", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("a salon master cannot read a colleague's notes")
    void should_forbidRead_when_otherSalonMaster() {
        SeededSalon salon = fixtures.seedSalon();
        SeededMaster colleague = fixtures.seedSalonMaster(salon);
        SeededMaster me = fixtures.seedSalonMaster(salon);

        assertThat(list(colleague.masterId(), me.user(), 7).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("client and anonymous callers are refused on every endpoint")
    void should_refuse_when_clientOrAnonymous() {
        SeededMaster master = fixtures.seedIndependentMaster();
        Actor client = fixtures.seedUser(Role.CLIENT);

        assertThat(post(master.masterId(), client).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(list(master.masterId(), client, 7).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(restTemplate.getForEntity("/api/v1/masters/" + master.masterId()
                + "/time-blocks?from=2030-01-01T00:00:00Z&to=2030-01-02T00:00:00Z", String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("PUT and DELETE of an unknown or foreign note id are 404")
    void should_return404_when_noteIsNotOnThisMaster() {
        SeededMaster own = fixtures.seedIndependentMaster();
        SeededMaster other = fixtures.seedIndependentMaster();
        UUID foreignNote = seedNote(other.masterId());
        String foreignPath = "/api/v1/masters/" + own.masterId() + "/time-blocks/" + foreignNote;

        ResponseEntity<String> put = restTemplate.exchange(foreignPath, HttpMethod.PUT,
                new HttpEntity<>(body(), auth(own.user())), String.class);
        ResponseEntity<String> del = restTemplate.exchange(foreignPath, HttpMethod.DELETE,
                new HttpEntity<>(auth(own.user())), String.class);

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(del.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM master_time_blocks", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("read window over 93 days is 400; a note in the past is a 400 field error")
    void should_return400_when_windowTooWideOrEndInPast() throws Exception {
        SeededMaster master = fixtures.seedIndependentMaster();
        Instant past = Instant.now().minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        String pastBody = """
                {"startsAt":"%s","endsAt":"%s","description":"x"}
                """.formatted(past, past.plus(1, ChronoUnit.HOURS));

        ResponseEntity<String> wide = list(master.masterId(), master.user(), 94);
        ResponseEntity<String> inPast = restTemplate.exchange("/api/v1/masters/" + master.masterId() + "/time-blocks",
                HttpMethod.POST, new HttpEntity<>(pastBody, auth(master.user())), String.class);

        assertThat(wide.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(inPast.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(objectMapper.readTree(inPast.getBody()).path("errors").has("endsAt")).isTrue();
    }

    @Test
    @DisplayName("owner lists notes overlapping the window, newest data intact; no public response carries a note")
    void should_exposeNoteOnlyToProvider_when_publicEndpointsRead() throws Exception {
        SeededMaster master = fixtures.seedIndependentMaster();
        jdbcTemplate.update("UPDATE masters SET booking_slug = ? WHERE id = ?", "tb-" + master.masterId(), master.masterId());
        seedNote(master.masterId());

        ResponseEntity<String> own = list(master.masterId(), master.user(), 7);
        ResponseEntity<String> publicProfile = restTemplate.getForEntity("/api/v1/masters/" + master.masterId(), String.class);
        ResponseEntity<String> publicInfo = restTemplate.getForEntity("/api/v1/book/tb-" + master.masterId() + "/info", String.class);

        JsonNode data = objectMapper.readTree(own.getBody()).path("data");
        assertThat(data).hasSize(1);
        assertThat(data.get(0).path("description").asText()).isEqualTo(SECRET_DESCRIPTION);
        assertThat(publicProfile.getBody()).doesNotContain(SECRET_DESCRIPTION).doesNotContain("time-block");
        assertThat(publicInfo.getBody()).doesNotContain(SECRET_DESCRIPTION);
    }

    @Test
    @DisplayName("501st future note is 409 TIME_BLOCK_LIMIT_REACHED; a control character in the description is 400")
    void should_return409AtCapAnd400OnControlChar_when_creating() throws Exception {
        SeededMaster master = fixtures.seedIndependentMaster();
        noteFixtures.saveFutureNotes(master.masterId(), 500, 10);
        Instant from = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        String ctrl = """
                {"startsAt":"%s","endsAt":"%s","description":"a\\u0001b"}
                """.formatted(from, from.plus(1, ChronoUnit.HOURS));

        ResponseEntity<String> atCap = post(master.masterId(), master.user());
        ResponseEntity<String> control = restTemplate.exchange("/api/v1/masters/" + master.masterId() + "/time-blocks",
                HttpMethod.POST, new HttpEntity<>(ctrl, auth(master.user())), String.class);

        assertThat(atCap.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(objectMapper.readTree(atCap.getBody()).path("data").path("code").asText())
                .isEqualTo("TIME_BLOCK_LIMIT_REACHED");
        assertThat(control.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ── description / range boundaries (Q8, Q20) ──────────────────────────────────

    @ParameterizedTest(name = "description of {0} chars -> {1}")
    @CsvSource({"1,201", "200,201", "0,400", "201,400"})
    @DisplayName("description length: 1 and 200 accepted, 0 and 201 rejected with a description field error")
    void should_enforceDescriptionBounds_when_creating(int length, int expected) throws Exception {
        SeededMaster master = fixtures.seedIndependentMaster();
        Instant from = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);

        ResponseEntity<String> resp = postJson(master.masterId(), master.user(),
                json(from, from.plus(1, ChronoUnit.HOURS), "x".repeat(length)));

        assertThat(resp.getStatusCode().value()).as("body=%s", resp.getBody()).isEqualTo(expected);
        if (expected == 400) {
            assertThat(objectMapper.readTree(resp.getBody()).path("errors").has("description")).isTrue();
        }
    }

    @ParameterizedTest(name = "200 chars padded with 2 spaces each side -> {0}; 201 trimmed -> 400")
    @CsvSource({"200,201", "201,400"})
    @DisplayName("description length is validated on the trimmed value and stored trimmed")
    void should_validateTrimmedLength_when_descriptionHasSurroundingSpaces(int trimmedLength, int expected) throws Exception {
        SeededMaster master = fixtures.seedIndependentMaster();
        Instant from = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        String trimmed = "x".repeat(trimmedLength);

        ResponseEntity<String> resp = postJson(master.masterId(), master.user(),
                json(from, from.plus(1, ChronoUnit.HOURS), "  " + trimmed + "  "));

        assertThat(resp.getStatusCode().value()).as("body=%s", resp.getBody()).isEqualTo(expected);
        if (expected == 201) {
            assertThat(objectMapper.readTree(resp.getBody()).path("data").path("description").asText()).isEqualTo(trimmed);
        } else {
            assertThat(objectMapper.readTree(resp.getBody()).path("errors").has("description")).isTrue();
        }
    }

    @Test
    @DisplayName("a whitespace-only description is 400 with a description field error")
    void should_return400_when_descriptionIsWhitespaceOnly() throws Exception {
        SeededMaster master = fixtures.seedIndependentMaster();
        Instant from = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);

        ResponseEntity<String> resp = postJson(master.masterId(), master.user(),
                json(from, from.plus(1, ChronoUnit.HOURS), "   \t "));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(objectMapper.readTree(resp.getBody()).path("errors").has("description")).isTrue();
        assertThat(timeBlockRepository.count()).isZero();
    }

    @ParameterizedTest(name = "endsAt = startsAt + {0} min -> 400")
    @CsvSource({"0", "-60"})
    @DisplayName("endsAt equal to or before startsAt is 400 with an endsAt field error; nothing is stored")
    void should_return400_when_endIsNotAfterStart(long minutes) throws Exception {
        SeededMaster master = fixtures.seedIndependentMaster();
        Instant from = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);

        ResponseEntity<String> resp = postJson(master.masterId(), master.user(),
                json(from, from.plus(minutes, ChronoUnit.MINUTES), "x"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(objectMapper.readTree(resp.getBody()).path("errors").has("endsAt")).isTrue();
        assertThat(timeBlockRepository.count()).isZero();
    }

    // ── 409 body shapes over HTTP ─────────────────────────────────────────────────

    @Test
    @DisplayName("409 booking conflict body: data.code and every field of data.conflicts[0]")
    void should_pinConflictBodyShape_when_noteOverlapsBooking() throws Exception {
        SeededMaster master = fixtures.seedIndependentMaster();
        UUID serviceId = fixtures.createMasterService(master, "Манікюр-611");
        Actor client = fixtures.seedUser(Role.CLIENT);
        java.time.LocalDate day = java.time.LocalDate.now(com.beautica.common.TimeZones.KYIV).plusDays(3);
        UUID bookingId = fixtures.insertConfirmedBooking(client.userId(), master.masterId(), serviceId, day,
                java.time.LocalTime.NOON);
        Instant from = day.atTime(11, 0).atZone(com.beautica.common.TimeZones.KYIV).toInstant();

        ResponseEntity<String> resp = postJson(master.masterId(), master.user(),
                json(from, from.plus(3, ChronoUnit.HOURS), SECRET_DESCRIPTION));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode root = objectMapper.readTree(resp.getBody());
        JsonNode conflict = root.path("data").path("conflicts").get(0);
        assertThat(root.path("success").asBoolean()).isFalse();
        assertThat(root.path("data").path("code").asText()).isEqualTo("TIME_BLOCK_BOOKING_CONFLICT");
        assertThat(root.path("data").path("conflicts")).hasSize(1);
        assertThat(conflict.path("bookingId").asText()).isEqualTo(bookingId.toString());
        assertThat(java.time.OffsetDateTime.parse(conflict.path("startsAt").asText()).toInstant())
                .isEqualTo(day.atTime(12, 0).atZone(com.beautica.common.TimeZones.KYIV).toInstant());
        assertThat(java.time.OffsetDateTime.parse(conflict.path("endsAt").asText()).toInstant())
                .isEqualTo(day.atTime(13, 0).atZone(com.beautica.common.TimeZones.KYIV).toInstant());
        assertThat(conflict.path("serviceName").asText()).isNotBlank();
        assertThat(conflict.has("clientDisplayName")).isTrue();
        assertThat(resp.getBody()).doesNotContain(SECRET_DESCRIPTION);
    }

    @Test
    @DisplayName("409 cap body: success=false, data.code TIME_BLOCK_LIMIT_REACHED, no conflicts key")
    void should_pinLimitBodyShape_when_capReached() throws Exception {
        SeededMaster master = fixtures.seedIndependentMaster();
        noteFixtures.saveFutureNotes(master.masterId(), 500, 10);

        ResponseEntity<String> resp = post(master.masterId(), master.user());

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode root = objectMapper.readTree(resp.getBody());
        assertThat(root.path("success").asBoolean()).isFalse();
        assertThat(root.path("data").path("code").asText()).isEqualTo("TIME_BLOCK_LIMIT_REACHED");
        assertThat(root.path("data").has("conflicts")).isFalse();
    }
}
