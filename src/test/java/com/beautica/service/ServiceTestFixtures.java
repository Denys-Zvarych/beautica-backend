package com.beautica.service;

import com.beautica.auth.dto.AuthResponse;
import com.beautica.auth.dto.LoginRequest;
import com.beautica.auth.dto.RegisterIndependentMasterRequest;
import com.beautica.booking.dto.CreateBookingRequest;
import com.beautica.common.ApiResponse;
import com.beautica.common.TimeZones;
import com.beautica.service.dto.BulkCreateServicesRequest;
import com.beautica.service.dto.BulkServiceItemRequest;
import com.beautica.service.dto.CreateServiceDefinitionRequest;
import com.beautica.service.entity.PriceType;
import com.beautica.service.dto.MasterServiceResponse;
import com.beautica.service.dto.ServiceDefinitionResponse;
import com.beautica.support.LocalityTestLookup;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

public class ServiceTestFixtures {

    static final String TEST_PASSWORD = "Str0ngP@ss1!";

    /** Seeds per-JVM unique phone suffixes so repeated independent-master registrations never collide. */
    private static final AtomicLong PHONE_SEQUENCE = new AtomicLong(System.nanoTime() % 10_000_000L);
    private static final long PHONE_SUFFIX_SPACE = 10_000_000L;

    private final TestRestTemplate restTemplate;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final PasswordEncoder passwordEncoder;

    public ServiceTestFixtures(
            TestRestTemplate restTemplate,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            PasswordEncoder passwordEncoder
    ) {
        this.restTemplate = restTemplate;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.passwordEncoder = passwordEncoder;
    }

    public String createSalonOwnerAndGetToken(String rawEmail) throws Exception {
        // Store the email the way /auth/login normalises it (lower-case), so a mixed-case caller
        // still finds its user.
        String email = rawEmail.toLowerCase(Locale.ROOT);
        String hash = passwordEncoder.encode(TEST_PASSWORD);
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                UUID.randomUUID(), email, hash);

        ResponseEntity<String> resp = restTemplate.postForEntity(
                "/api/v1/auth/login", new LoginRequest(email, TEST_PASSWORD), String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var body = objectMapper.readValue(resp.getBody(), new TypeReference<ApiResponse<AuthResponse>>() {});
        return body.data().accessToken();
    }

    /**
     * A logged-in SALON_OWNER with one salon, returned as the owner's user id — the shape the category-request
     * and service-type-suggestion flows need for their {@code requested_by_user_id} FK.
     */
    public UUID createSalonOwnerWithSalonAndGetUserId(String email) throws Exception {
        UUID salonId = createSalon(createSalonOwnerAndGetToken(email), "Requester Salon");
        return jdbcTemplate.queryForObject("SELECT owner_id FROM salons WHERE id = ?", UUID.class, salonId);
    }

    public UUID createSalon(String ownerToken, String name) throws Exception {
        // Vinnytsia has no urban districts in the official KATOTTH classifier, so
        // no districtId is required — only cityId is mandatory for provider locality.
        UUID cityId = LocalityTestLookup.majorCityIdByName(jdbcTemplate, "Вінниця");
        // street + buildingNo are now @NotBlank on CreateSalonRequest (Phase 10.6
        // reversal); include a valid pair so this shared HTTP-boundary fixture clears
        // @Valid and returns 201 for every downstream integration test that relies on it.
        String body = "{\"name\":\"" + name + "\",\"cityId\":\"" + cityId
                + "\",\"street\":\"вул. Хрещатик\",\"buildingNo\":\"1\"}";
        ResponseEntity<String> resp = restTemplate.exchange(
                "/api/v1/salons", HttpMethod.POST,
                new HttpEntity<>(body, bearerHeaders(ownerToken)),
                String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var parsed = objectMapper.readValue(
                resp.getBody(), new TypeReference<ApiResponse<com.beautica.salon.dto.SalonResponse>>() {});
        return parsed.data().id();
    }

    /**
     * Inserts a salon (with a fresh SALON_OWNER user) directly via JDBC and returns its id.
     * Used when a test needs a second, foreign salon + master but does NOT need to act as that
     * owner — avoiding an extra {@code /auth/login} round-trip (and its per-IP bucket cost).
     */
    UUID insertSalonWithOwner(String name) {
        UUID cityId = LocalityTestLookup.majorCityIdByName(jdbcTemplate, "Вінниця");
        UUID ownerUserId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                ownerUserId, "jdbc-owner-" + UUID.randomUUID() + "@beautica.test",
                passwordEncoder.encode(TEST_PASSWORD));
        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, city_id, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, true, NOW(), NOW())",
                salonId, ownerUserId, name, cityId);
        return salonId;
    }

    public UUID createSalonMaster(UUID salonId) {
        UUID masterUserId = UUID.randomUUID();
        String masterEmail = "master-" + UUID.randomUUID() + "@beautica.test";
        String hash = passwordEncoder.encode(TEST_PASSWORD);
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, is_active, email_verified) VALUES (?, ?, ?, 'SALON_MASTER', ?, true, true)",
                masterUserId, masterEmail, hash, salonId);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, is_active, created_at, updated_at) VALUES (?, ?, ?, 'SALON_MASTER', true, NOW(), NOW())",
                masterId, masterUserId, salonId);
        return masterId;
    }

    UUID createServiceDefinition(String ownerToken, UUID salonId, CreateServiceDefinitionRequest request)
            throws Exception {
        ResponseEntity<String> resp = restTemplate.exchange(
                "/api/v1/salons/" + salonId + "/services", HttpMethod.POST,
                new HttpEntity<>(request, bearerHeaders(ownerToken)),
                String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var parsed = objectMapper.readValue(
                resp.getBody(), new TypeReference<ApiResponse<ServiceDefinitionResponse>>() {});
        return parsed.data().id();
    }

    public UUID createServiceDefinition(String ownerToken, UUID salonId, String name) throws Exception {
        UUID serviceTypeId = resolveServiceTypeIdForCategory("NAIL_SERVICE");
        return createServiceDefinition(ownerToken, salonId,
                new CreateServiceDefinitionRequest(name, null, "NAIL_SERVICE", 60, 0,
                        PriceType.FIXED, new BigDecimal("500.00"), null, null, serviceTypeId));
    }

    /**
     * Resolves a real, selectable {@code service_types.id} whose {@code platform_category_name}
     * equals {@code category} and whose parent platform category is APPROVED + active. Since
     * Phase 16.x / V111, {@code service_type_id} is MANDATORY on every create path and must
     * belong to the request's category (Phase 16.3 cross-field guard). Fixtures resolve the
     * FK here so the create request satisfies both the {@code @NotNull} DTO constraint and the
     * category-consistency check with a genuinely seeded type — never a fabricated UUID.
     */
    UUID resolveServiceTypeIdForCategory(String category) {
        return jdbcTemplate.queryForObject(
                "SELECT st.id FROM service_types st "
                        + "JOIN platform_categories pc ON pc.name = st.platform_category_name "
                        + "WHERE st.platform_category_name = ? AND st.is_active = TRUE "
                        + "AND pc.active = TRUE AND pc.status = 'APPROVED' "
                        + "ORDER BY st.name_uk LIMIT 1",
                UUID.class, category);
    }

    String createIndependentMasterAndGetToken(String email) throws Exception {
        var request = new RegisterIndependentMasterRequest(email, TEST_PASSWORD, "Anna", "Kovalenko", nextUniquePhone(),
                true, "2026-11-07", "2026-10-20"); // phase 442: full consent is the default fixture path
        ResponseEntity<String> resp = restTemplate.postForEntity(
                "/api/v1/auth/register/independent-master", request, String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        // Phase 1.7: registration no longer issues tokens; mark email verified then login.
        // Registration stores the email lower-cased, so match it the same way; a silent 0-row
        // update would leave the account unverified and fail the login below misleadingly.
        int verified = jdbcTemplate.update(
                "UPDATE users SET email_verified = true WHERE email = lower(?)", email);
        assertThat(verified).as("verify UPDATE must hit the registered row for %s", email).isEqualTo(1);
        ResponseEntity<String> loginResp = restTemplate.postForEntity(
                "/api/v1/auth/login", new LoginRequest(email, TEST_PASSWORD), String.class);
        assertThat(loginResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var body = objectMapper.readValue(loginResp.getBody(), new TypeReference<ApiResponse<AuthResponse>>() {});
        return body.data().accessToken();
    }

    /** A fresh, valid Ukrainian mobile number ({@code +38050} + 7 digits), unique within the JVM. */
    private static String nextUniquePhone() {
        return String.format("+38050%07d", PHONE_SEQUENCE.getAndIncrement() % PHONE_SUFFIX_SPACE);
    }

    UUID createIndependentMasterService(String indepToken, String name) throws Exception {
        UUID serviceTypeId = resolveServiceTypeIdForCategory("NAIL_SERVICE");
        var request = new CreateServiceDefinitionRequest(name, null, "NAIL_SERVICE", 60, 0,
                PriceType.FIXED, new BigDecimal("500.00"), null, null, serviceTypeId);
        ResponseEntity<String> resp = restTemplate.exchange(
                "/api/v1/independent-masters/me/services", HttpMethod.POST,
                new HttpEntity<>(request, bearerHeaders(indepToken)),
                String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var parsed = objectMapper.readValue(
                resp.getBody(), new TypeReference<ApiResponse<MasterServiceResponse>>() {});
        return parsed.data().serviceDefinition().id();
    }

    /**
     * Creates a SALON_ADMIN user assigned to {@code salonId} and returns a bearer token.
     * canManageSalon resolves the admin's authority via users.salon_id, so the assignment
     * must be persisted for the on-behalf bulk endpoint to authorize the admin.
     */
    public String createSalonAdminAndGetToken(UUID salonId, String rawEmail) throws Exception {
        String email = rawEmail.toLowerCase(Locale.ROOT);
        String hash = passwordEncoder.encode(TEST_PASSWORD);
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'SALON_ADMIN', ?, true, true)",
                UUID.randomUUID(), email, hash, salonId);

        ResponseEntity<String> resp = restTemplate.postForEntity(
                "/api/v1/auth/login", new LoginRequest(email, TEST_PASSWORD), String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var body = objectMapper.readValue(resp.getBody(), new TypeReference<ApiResponse<AuthResponse>>() {});
        return body.data().accessToken();
    }

    /**
     * Creates a SALON_MASTER user assigned to {@code salonId} (users.salon_id) and returns a
     * bearer token. Phase 306 D2/D6 role fast-path rejects SALON_MASTER before any master-row or
     * salon lookup, so no {@code masters} row is required for the read-only-role rejection tests
     * this backs.
     */
    String createSalonMasterAndGetToken(UUID salonId, String email) throws Exception {
        String hash = passwordEncoder.encode(TEST_PASSWORD);
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'SALON_MASTER', ?, true, true)",
                UUID.randomUUID(), email, hash, salonId);

        ResponseEntity<String> resp = restTemplate.postForEntity(
                "/api/v1/auth/login", new LoginRequest(email, TEST_PASSWORD), String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var body = objectMapper.readValue(resp.getBody(), new TypeReference<ApiResponse<AuthResponse>>() {});
        return body.data().accessToken();
    }

    /**
     * A {@code masters} row id paired with the login token of the SALON_MASTER who owns it — the
     * shape Phase 310's own-row read tests need, since {@link #createSalonMasterAndGetToken}
     * deliberately creates NO {@code masters} row (see its javadoc).
     */
    record SalonMasterFixture(UUID masterId, String token) {}

    /**
     * Creates a SALON_MASTER user assigned to {@code salonId} WITH a corresponding {@code
     * masters} row — unlike {@link #createSalonMasterAndGetToken}, which deliberately omits one
     * for the role-fast-path rejection tests it backs. Phase 310's own-row read predicate
     * resolves the actor through {@code masterRepository.findByIdWithUserAndSalon(masterId)} and
     * compares {@code masters.user_id} to the actor, so a genuine own-row test needs this row to
     * exist and to be linked to the returned token's user.
     */
    SalonMasterFixture createSalonMasterWithRowAndGetToken(UUID salonId, String email) throws Exception {
        UUID masterUserId = UUID.randomUUID();
        String hash = passwordEncoder.encode(TEST_PASSWORD);
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'SALON_MASTER', ?, true, true)",
                masterUserId, email, hash, salonId);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'SALON_MASTER', true, NOW(), NOW())",
                masterId, masterUserId, salonId);

        ResponseEntity<String> resp = restTemplate.postForEntity(
                "/api/v1/auth/login", new LoginRequest(email, TEST_PASSWORD), String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var body = objectMapper.readValue(resp.getBody(), new TypeReference<ApiResponse<AuthResponse>>() {});
        return new SalonMasterFixture(masterId, body.data().accessToken());
    }

    /** Seeds an email-verified CLIENT and logs in, returning a fresh access token. */
    public String createClientAndGetToken(String email) throws Exception {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'CLIENT', true, true)",
                UUID.randomUUID(), email, passwordEncoder.encode(TEST_PASSWORD));
        ResponseEntity<String> resp = restTemplate.postForEntity(
                "/api/v1/auth/login", new LoginRequest(email, TEST_PASSWORD), String.class);
        assertThat(resp.getStatusCode())
                .as("seeded CLIENT must log in, body=%s", resp.getBody())
                .isEqualTo(HttpStatus.OK);
        var body = objectMapper.readValue(resp.getBody(), new TypeReference<ApiResponse<AuthResponse>>() {});
        return body.data().accessToken();
    }

    /**
     * Books {@code masterId}'s 10:00 Kyiv slot on {@code day} for its single active service through
     * the real {@code POST /bookings} API (as a fresh CLIENT), asserting 201 — so every write-path
     * eviction a real booking triggers runs. Shared by the strict-bookability ITs (B523).
     */
    public void bookTenOClockSlot(UUID masterId, LocalDate day) throws Exception {
        UUID assignmentId = jdbcTemplate.queryForObject(
                "SELECT id FROM master_services WHERE master_id = ? AND is_active = true", UUID.class, masterId);
        String clientToken = createClientAndGetToken("strict-book-" + System.nanoTime() + "@beautica.test");
        ResponseEntity<String> booked = restTemplate.exchange("/api/v1/bookings", HttpMethod.POST,
                new HttpEntity<>(new CreateBookingRequest(masterId, assignmentId,
                        ZonedDateTime.of(day, LocalTime.of(10, 0), TimeZones.KYIV),
                        null, null, false),
                        bearerHeaders(clientToken)),
                String.class);
        assertThat(booked.getStatusCode()).as(booked.getBody()).isEqualTo(HttpStatus.CREATED);
    }

    /**
     * Returns the {@code masters.id} of the salon's owner-operated row. {@code createSalon}
     * creates that active {@code SALON_OWNER} row with the owner's first salon, and it is
     * permanent (Phase 346 removed the Phase 12.4 toggle endpoints). Its {@code salon_id} is the
     * owner's own salon, so it takes the salon bulk-create branch with no special-casing
     * (Phase 302 D5).
     */
    UUID ownerMasterId(UUID salonId) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM masters WHERE salon_id = ? AND master_type = 'SALON_OWNER' AND is_active = true",
                UUID.class, salonId);
    }

    /** Resolves the master row id created when an independent master registers (1:1 with the user). */
    public UUID resolveMasterIdForUserEmail(String email) {
        return jdbcTemplate.queryForObject(
                "SELECT m.id FROM masters m JOIN users u ON u.id = m.user_id WHERE u.email = ?",
                UUID.class, email);
    }

    /**
     * Returns up to {@code limit} active, seeded service types (id + nameUk + platform
     * category name) whose category is an APPROVED+active platform category — i.e. fully
     * selectable for the bulk-create flow. Distinct categories preferred is not required;
     * the test only needs valid, resolvable ids.
     */
    public java.util.List<SeededServiceType> activeSelectableServiceTypes(int limit) {
        return jdbcTemplate.query(
                "SELECT st.id, st.name_uk, st.platform_category_name "
                        + "FROM service_types st "
                        + "JOIN platform_categories pc ON pc.name = st.platform_category_name "
                        + "WHERE st.is_active = TRUE AND pc.active = TRUE AND pc.status = 'APPROVED' "
                        + "ORDER BY st.name_uk LIMIT ?",
                (rs, n) -> new SeededServiceType(
                        rs.getObject("id", UUID.class),
                        rs.getString("name_uk"),
                        rs.getString("platform_category_name")),
                limit);
    }

    long countServiceDefinitionsForMaster(UUID masterId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM service_definitions WHERE owner_id = ?", Long.class, masterId);
        return count == null ? 0L : count;
    }

    /**
     * Counts {@code service_definitions} rows for an explicit {@code (owner_type, owner_id)} pair.
     *
     * <p>Needed since Phase 302: a salon master's definitions are {@code SALON}-owned, so
     * {@link #countServiceDefinitionsForMaster} — which keys on the master row id — legitimately
     * reports zero for them. Assertions about a salon's catalogue must name the salon.
     */
    long countServiceDefinitionsForOwner(String ownerType, UUID ownerId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM service_definitions WHERE owner_type = ? AND owner_id = ?",
                Long.class, ownerType, ownerId);
        return count == null ? 0L : count;
    }

    /**
     * The ACTIVE {@code service_definitions} a master actually performs, resolved through
     * {@code master_services} rather than through {@code owner_id}.
     *
     * <p>This is the ownership-agnostic notion of "this master's menu", and the one that stayed
     * true across Phase 302: the assignment row is what says <em>this master performs this
     * service</em>, whether the definition is owned by the master (independent) or by the salon.
     */
    java.util.List<UUID> activeDefinitionIdsAssignedToMaster(UUID masterId) {
        return jdbcTemplate.queryForList(
                "SELECT sd.id FROM service_definitions sd "
                        + "JOIN master_services ms ON ms.service_def_id = sd.id "
                        + "WHERE ms.master_id = ? AND ms.is_active = TRUE AND sd.is_active = TRUE "
                        + "ORDER BY sd.created_at",
                UUID.class, masterId);
    }

    /**
     * Gives {@code masterId} an open-ended weekly template with a 09:00–17:00 interval on EVERY
     * ISO weekday, so the master always has free future slots.
     *
     * <p>Required by any assertion against {@code GET /salons/&#123;salonId&#125;/services}: that
     * catalogue applies the Phase 23.x free-slot bookability gate, so a schedule-less master's
     * services are invisible there by deliberate contract (Phase 305 D1) — an empty catalogue
     * would otherwise be mistaken for an ownership bug. Every weekday is seeded rather than just
     * today's so the fixture cannot go stale when the suite runs after 17:00 local.
     */
    void seedUsableSchedule(UUID masterId) {
        com.beautica.support.BookableMasterSeeder.seedUsableSchedule(jdbcTemplate, masterId);
    }

    /** Bare active INDEPENDENT_MASTER (user + masters row), no service, no schedule, no city. */
    public UUID seedBareIndependentMaster() {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, first_name, last_name, "
                        + "is_active, email_verified) VALUES (?, ?, 'x', 'INDEPENDENT_MASTER', "
                        + "'Batch', 'Master', true, true)",
                userId, "batch-master-" + userId + "@beautica.test");
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, master_type, review_count, is_active, "
                        + "created_at, updated_at) VALUES (?, ?, 'INDEPENDENT_MASTER', 0, true, NOW(), NOW())",
                masterId, userId);
        return masterId;
    }

    /** Active CLIENT user row (no login needed). */
    public UUID seedClientUser() {
        UUID clientId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                        + "VALUES (?, ?, 'x', 'CLIENT', true, true)",
                clientId, "batch-client-" + clientId + "@beautica.test");
        return clientId;
    }

    /** Weekly template over {@code [validFrom, validTo]} with {@code start-end} on EVERY ISO weekday. */
    public void seedIntervalSchedule(UUID masterId, LocalDate validFrom, LocalDate validTo,
            LocalTime start, LocalTime end) {
        UUID scheduleId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO weekly_schedules (id, master_id, valid_from, valid_to, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, NOW(), NOW())",
                scheduleId, masterId, validFrom, validTo);
        for (int isoDow = 1; isoDow <= 7; isoDow++) {
            jdbcTemplate.update(
                    "INSERT INTO working_intervals (id, schedule_id, day_of_week, start_time, end_time) "
                            + "VALUES (?, ?, ?, ?, ?)",
                    UUID.randomUUID(), scheduleId, isoDow, start, end);
        }
    }

    /** EXPLICIT_TIMES template over {@code [validFrom, validTo]} with the given start times on every ISO weekday. */
    public void seedExplicitTimesSchedule(UUID masterId, LocalDate validFrom, LocalDate validTo,
            LocalTime... times) {
        UUID scheduleId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO weekly_schedules (id, master_id, valid_from, valid_to, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, NOW(), NOW())",
                scheduleId, masterId, validFrom, validTo);
        for (int isoDow = 1; isoDow <= 7; isoDow++) {
            for (LocalTime time : times) {
                jdbcTemplate.update(
                        "INSERT INTO working_interval_times (id, schedule_id, day_of_week, slot_time) "
                                + "VALUES (?, ?, ?, ?)",
                        UUID.randomUUID(), scheduleId, isoDow, time);
            }
        }
    }

    /** CONFIRMED booking row over {@code [startsAt, endsAt)} via raw JDBC (no API side effects). */
    public void seedConfirmedBooking(UUID masterId, UUID masterServiceId, UUID clientId,
            java.time.OffsetDateTime startsAt, java.time.OffsetDateTime endsAt) {
        jdbcTemplate.update(
                "INSERT INTO bookings (id, client_id, master_id, master_service_id, status, "
                        + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                        + "buffer_minutes_at_booking, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'CONFIRMED', ?, ?, 500.00, 60, 0, NOW(), NOW())",
                UUID.randomUUID(), clientId, masterId, masterServiceId, startsAt, endsAt);
    }

    /** Calendar note (master time block) over {@code [startsAt, endsAt)}. */
    public void seedMasterTimeBlock(UUID masterId, java.time.OffsetDateTime startsAt,
            java.time.OffsetDateTime endsAt) {
        jdbcTemplate.update(
                "INSERT INTO master_time_blocks (id, master_id, starts_at, ends_at, description) "
                        + "VALUES (?, ?, ?, ?, 'note')",
                UUID.randomUUID(), masterId, startsAt, endsAt);
    }

    /**
     * Reads the denormalised {@code masters.min_effective_price} (V58) straight from the DB —
     * never through an API projection, so the assertion pins the persisted column that the
     * search/browse ordering actually reads, not a value recomputed on the way out.
     *
     * @return {@code null} when the master has no active service (the column's "no bookable
     *         price" encoding)
     */
    BigDecimal minEffectivePriceForMaster(UUID masterId) {
        return jdbcTemplate.queryForObject(
                "SELECT min_effective_price FROM masters WHERE id = ?", BigDecimal.class, masterId);
    }

    public record SeededServiceType(UUID id, String nameUk, String platformCategoryName) {
    }

    /**
     * Inserts an ACTIVE {@code service_definitions} row owned by {@code masterId} with NO
     * {@code master_services} assignment, via JDBC.
     *
     * <p>Direct SQL is required, not a bug: no endpoint can produce this state in one call, because
     * every create path writes the definition and its assignment together. It arises in production
     * over time — an assignment deactivated while its definition stays active.
     *
     * <p>{@code owner_type = 'INDEPENDENT_MASTER'} with {@code owner_id = masters.id} is also the
     * pre-Phase-302 legacy shape {@code V164__backfill_salon_owned_master_service_definitions.sql}
     * promotes to {@code SALON} ownership — see {@link #applyV164Backfill()}. Promoted here
     * (originally {@code BulkServiceSetupIntegrationTest}-private) so
     * {@code SalonCatalogueVisibilityIT}'s Phase 303 case 12 reuses the exact same legacy row
     * shape instead of re-deriving it (REUSE-FIRST).
     */
    UUID insertActiveDefinitionWithoutAssignment(UUID masterId, UUID serviceTypeId) {
        return insertActiveDefinitionWithoutAssignment(masterId, serviceTypeId, "Orphaned Active Service");
    }

    /**
     * Same row as {@link #insertActiveDefinitionWithoutAssignment(UUID, UUID)} (60 хв) with an explicit
     * {@code name}. Phase 464: the duplicate key includes the name, so a test that wants a bulk item
     * (which always stores the type's {@code nameUk}) to collide with this row passes that name.
     */
    UUID insertActiveDefinitionWithoutAssignment(UUID masterId, UUID serviceTypeId, String name) {
        UUID defId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, "
                        + "base_duration_minutes, price_type, base_price, buffer_minutes_after, "
                        + "is_active, created_at, updated_at) "
                        + "VALUES (?, 'INDEPENDENT_MASTER', ?, ?, ?, 60, "
                        + "'FIXED', 400.00, 0, true, NOW(), NOW())",
                defId, masterId, name, serviceTypeId);
        return defId;
    }

    private String v164MigrationSql;

    private String v164Sql() throws Exception {
        if (v164MigrationSql == null) {
            try (InputStream in = new ClassPathResource(
                    "db/migration/V164__backfill_salon_owned_master_service_definitions.sql")
                    .getInputStream()) {
                v164MigrationSql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        return v164MigrationSql;
    }

    /**
     * Re-applies V164's SQL body directly against this Spring-managed dataSource — Testcontainers
     * already ran V164 once at boot, on an empty schema, where it was the documented no-op, so it
     * will not re-run through Flyway. Re-executing its body is the same technique
     * {@code V164SalonOwnedBackfillMigrationTest} uses to exercise the migration against
     * legacy-shaped data seeded mid-test.
     *
     * <p>One simple-query {@code Statement.execute} call — the whole script must be sent as a
     * single call.
     */
    void applyV164Backfill() throws Exception {
        try (var conn = jdbcTemplate.getDataSource().getConnection();
             var stmt = conn.createStatement()) {
            stmt.execute(v164Sql());
        }
    }

    public HttpHeaders bearerHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    // ── service copies (phases 464–466) — shared by the copy ITs ──────────────────

    /** Unnamed FIXED bulk item: stored under the type's {@code nameUk}. */
    static BulkServiceItemRequest bulkItem(UUID typeId, int duration, String price) {
        return new BulkServiceItemRequest(typeId, duration, PriceType.FIXED, new BigDecimal(price), null, null);
    }

    /** Named FIXED bulk item: a copy distinct from the default-name one unless the names fold equal. */
    static BulkServiceItemRequest namedBulkItem(UUID typeId, int duration, String price, String name) {
        return new BulkServiceItemRequest(typeId, duration, PriceType.FIXED, new BigDecimal(price), null, null, name);
    }

    ResponseEntity<String> postIndependentBulk(String token, List<BulkServiceItemRequest> items) {
        return restTemplate.exchange("/api/v1/independent-masters/me/services/bulk", HttpMethod.POST,
                new HttpEntity<>(new BulkCreateServicesRequest(items), bearerHeaders(token)), String.class);
    }

    ResponseEntity<String> postSalonBulk(String token, UUID salonId, UUID masterId,
            List<BulkServiceItemRequest> items) {
        return restTemplate.exchange(
                "/api/v1/salons/" + salonId + "/masters/" + masterId + "/services/bulk", HttpMethod.POST,
                new HttpEntity<>(new BulkCreateServicesRequest(items), bearerHeaders(token)), String.class);
    }

    /** The {@code data} node of an {@code ApiResponse} body. */
    JsonNode data(ResponseEntity<String> resp) throws Exception {
        return objectMapper.readTree(resp.getBody()).path("data");
    }

    /** 409 {@code DUPLICATE_SERVICE} whose {@code existingServiceDefId} names {@code existingId}. */
    void assertDuplicateOf(ResponseEntity<String> resp, String existingId) throws Exception {
        assertThat(resp.getStatusCode()).as("body: %s", resp.getBody()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode body = data(resp);
        assertThat(body.path("code").asText()).isEqualTo("DUPLICATE_SERVICE");
        assertThat(body.path("existingServiceDefId").asText()).isEqualTo(existingId);
    }

    /**
     * The in-request duplicate 400 ({@code rejectDuplicateCopiesInRequest}): {@code handleBusiness}'s
     * genericised body — {@code success=false}, message {@code "Invalid request"}, no {@code data} —
     * so it can never be mistaken for the {@code DUPLICATE_SERVICE} 409 or the
     * {@code SERVICE_PRICE_SHAPE_MISMATCH} 400, which both carry a {@code data.code}.
     */
    void assertInRequestDuplicate400(ResponseEntity<String> resp) throws Exception {
        assertThat(resp.getStatusCode()).as("body: %s", resp.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        JsonNode body = objectMapper.readTree(resp.getBody());
        assertThat(body.path("success").asBoolean(true)).isFalse();
        assertThat(body.path("message").asText()).isEqualTo("Invalid request");
        assertThat(body.path("data").path("code").isMissingNode())
                .as("no branchable code — not the 409 DUPLICATE_SERVICE nor a price-shape 400").isTrue();
    }
}
