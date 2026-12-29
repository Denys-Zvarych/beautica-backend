package com.beautica.booking;

import com.beautica.auth.dto.AuthResponse;
import com.beautica.auth.dto.LoginRequest;
import com.beautica.common.ApiResponse;
import com.beautica.common.TimeZones;
import com.beautica.support.LocalityTestLookup;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shared HTTP + JDBC fixture helpers for the Phase 26.x {@code GET /bookings/me} integration-test
 * family — {@link BookingMyBookingsMultiStatusFilterIT} (26.1), {@link BookingMyBookingsSortIT}
 * (26.3), {@link BookingMyBookingsDateRangeFilterIT} (26.2). Extracted per backend-qa's own 26.2
 * audit (LOW finding — these seven helpers were byte-identical copy-paste across all three IT
 * classes, crossing the three-occurrence "extraction overdue" threshold, Q4 in the QA playbook).
 *
 * <p>Mirrors the {@code com.beautica.service.ServiceTestFixtures} convention already established
 * in this codebase: a package-private, constructor-injected plain class instantiated per test in
 * {@code @BeforeEach} — deliberately NOT a shared base class, so each IT keeps extending {@link
 * com.beautica.AbstractIntegrationTest} directly and its Spring context wiring is untouched.
 *
 * <p><b>What did NOT move here</b> — each IT's {@code insertBooking}/{@code callMyBookings*}
 * helpers were checked and found to have genuinely diverged (different SQL columns bound, different
 * parameter shapes: multi-status filter's insert takes a {@code status} enum string, sort's insert
 * additionally takes a {@code price} string, date-range's insert is always {@code CONFIRMED} and
 * takes no status at all), so those stay local to their own IT rather than being force-merged.
 *
 * <p>{@link SalonFixture}/{@code createSalon}/{@code createSalonService} were extracted here per
 * backend-qa's Phase 26.5 audit (LOW finding — {@code BookingMyBookedDaysIT} became the second IT
 * to need a full salon graph, crossing the Q4 "2+ occurrences" threshold). The two prior copies
 * (in {@link BookingMyBookingsMultiStatusFilterIT} and {@code BookingMyBookedDaysIT}) were
 * byte-identical except for a cosmetic test-suite email prefix on the seeded salon master
 * ({@code "mbmsf-salon-master-"} vs {@code "mbbd-salon-master-"}) — that field is never read back
 * by any caller (both suites address the master purely via {@link SalonFixture#masterId()}), so it
 * was safe to unify on a single generic prefix rather than threading a caller-supplied one through.
 *
 * <p><b>{@code public} (cycle-2 audit finding 5).</b> The class and the handful of members below
 * used cross-package by {@code com.beautica.booking.service.AppointmentClientLegCancelConcurrencyIT}
 * / {@code AppointmentCrossPathTransitionConcurrencyIT} are {@code public} specifically so those
 * two concurrency regression tests can live in {@code com.beautica.booking.service} — the same
 * package as {@code AppointmentTransitionService} — which in turn lets the header-lock methods they
 * {@code @MockitoSpyBean} stay package-private instead of being forced {@code public} purely for test
 * reachability. This is test-only source ({@code src/test}), never shipped.
 */
public class BookingTestFixtures {

    static final String TEST_PASSWORD = "Str0ngP@ss1!";

    private final TestRestTemplate restTemplate;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final PasswordEncoder passwordEncoder;

    public BookingTestFixtures(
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

    // ── B589 review-wall helpers (shared by the B589 ITs) ─────────────────────────────────────

    /** Operator SQL, exactly as in prod: the only way {@code users.is_review_account} is ever set. */
    public void flagReviewAccount(UUID userId) {
        jdbcTemplate.update("UPDATE users SET is_review_account = true WHERE id = ?", userId);
    }

    /** Flags the user behind {@code masterId}, making that master a review provider. */
    public void flagMasterUser(UUID masterId) {
        jdbcTemplate.update("UPDATE users SET is_review_account = true WHERE id = (SELECT user_id FROM masters WHERE id = ?)",
                masterId);
    }

    /** A unique throwaway e-mail for a B589 fixture user. */
    public String reviewTestEmail(String tag) {
        return "b589-" + tag + "-" + UUID.randomUUID() + "@beautica.test";
    }

    /** 10:00 Kyiv, {@code daysAhead} days from today (negative = past): inside the fixtures' 09:00-17:00 hours. */
    public java.time.OffsetDateTime kyivSlot(int daysAhead) {
        return ZonedDateTime.now(TimeZones.KYIV).plusDays(daysAhead).withHour(10).withMinute(0).withSecond(0)
                .withNano(0).toOffsetDateTime();
    }

    /** A raw 60-minute APP booking row of {@code clientId} on a master's service ({@code salonId} null = independent). */
    public UUID seedBooking(UUID clientId, UUID masterId, UUID serviceId, UUID salonId, String status, int daysFromNow) {
        UUID id = UUID.randomUUID();
        java.time.OffsetDateTime start = kyivSlot(daysFromNow);
        jdbcTemplate.update(
                "INSERT INTO bookings (id, client_id, master_id, master_service_id, salon_id, status, starts_at, ends_at, "
                        + "price_at_booking, duration_minutes_at_booking, buffer_minutes_at_booking, booking_source, "
                        + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 500.00, 60, 0, 'APP', NOW(), NOW())",
                id, clientId, masterId, serviceId, salonId, status, start, start.plusMinutes(60));
        return id;
    }

    /**
     * Resolves a real {@code cities.id} row for salon fixtures. This class does not extend
     * {@code AbstractIntegrationTest} (by design, see the class javadoc), so it cannot inherit
     * {@code majorCityIdByName}; it calls the shared {@link LocalityTestLookup} the base class
     * itself delegates to, rather than re-copying the SQL. {@code salons.city_id} is
     * {@code NOT NULL} as of V150 and carries an FK to {@code cities(id)}.
     */
    private UUID testCityId() {
        return LocalityTestLookup.majorCityIdByName(jdbcTemplate, "Вінниця");
    }

    public UUID createUser(String email, String role, UUID salonId) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, is_active, email_verified) "
                        + "VALUES (?, ?, ?, ?, ?, true, true)",
                id, email.toLowerCase(Locale.ROOT), passwordEncoder.encode(TEST_PASSWORD), role, salonId);
        return id;
    }

    /**
     * An additional {@code SALON_MASTER} in the given salon, with its own freshly created staff
     * {@code users} row — the shape an invited salon master has.
     *
     * <p>Extracted for the duplicated test-helper finding (backend-QA 2026-09-20, QA playbook
     * Q4) from
     * {@link BookingSalonBookingsIT} and {@link BookingSalonBookingsPartitionIT}, whose two copies
     * differed in exactly one token: the email prefix. That prefix is now a parameter, so callers
     * keep the per-class email namespacing that makes a failing fixture traceable to its IT.
     *
     * @param emailPrefix short per-IT tag for the generated staff email, e.g. {@code "bsb-extra"}
     */
    public UUID createExtraSalonMaster(UUID salonId, String emailPrefix) {
        String masterEmail = emailPrefix + "-master-" + System.nanoTime() + "@beautica.test";
        UUID masterUserId = createUser(masterEmail, "SALON_MASTER", salonId);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'SALON_MASTER', true, NOW(), NOW())",
                masterId, masterUserId, salonId);
        return masterId;
    }

    /**
     * An OWNER-AS-MASTER row — the shape {@code MasterService#createMasterForOwner} persists when a
     * salon owner also performs services: {@code master_type = 'SALON_OWNER'} with {@code user_id}
     * pointing at the OWNER's own {@code users} row rather than a separate staff account, which is
     * the whole difference from {@link #createExtraSalonMaster}.
     *
     * <p>Since phase 320 it is the only shape in which a {@code SALON_OWNER} actor still holds
     * provider review-authority, and therefore the only one whose page reaches
     * {@code BookingService#loadProviderReviewBatch}'s {@code client_reviews} probe.
     *
     * <p>Extracted for the duplicated test-helper finding (backend-QA 2026-09-20, QA playbook
     * Q4). It existed twice with
     * BYTE-IDENTICAL bodies under two different names — {@code createOwnerAsMaster} in
     * {@link BookingSalonBookingsIT} and {@code insertOwnerAsMaster} in
     * {@link BookingPriceRangeContractIT} — which is the worst form of duplication, because a
     * name-based search finds only half of it. The surviving name is {@code createOwnerAsMaster},
     * matching every other {@code create*} factory on this class. A THIRD copy in
     * {@code FavoriteMigrationIT} converged here on 2026-09-20 (test-hygiene LOW-2); it had been
     * missed because that class is in another feature package.
     *
     * <p>{@code avg_rating}/{@code review_count} are left to their column DEFAULTs — V4's
     * {@code masters} table declares {@code avg_rating NUMERIC(3,2) NOT NULL DEFAULT 0.00} and
     * {@code review_count INTEGER NOT NULL DEFAULT 0}, and no later migration alters either — so the
     * {@code FavoriteMigrationIT} copy's extra {@code 0.00, 0} column list was writing the defaults
     * back verbatim and is redundant, not a divergence worth keeping.
     */
    public UUID createOwnerAsMaster(UUID salonId, UUID ownerUserId) {
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'SALON_OWNER', true, NOW(), NOW())",
                masterId, ownerUserId, salonId);
        return masterId;
    }

    public UUID createIndependentMaster(String email) {
        UUID userId = createUser(email, "INDEPENDENT_MASTER", null);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, master_type, avg_rating, review_count, is_active, "
                        + "created_at, updated_at) VALUES (?, ?, 'INDEPENDENT_MASTER', 0.00, 0, true, NOW(), NOW())",
                masterId, userId);
        return masterId;
    }

    /**
     * Gives a seeded master's {@code users} row a random first/last name and returns the display name
     * ({@code "first last"}) the API renders. Every {@code create*Master} factory here leaves the names
     * NULL, so a {@code masterName} assertion against them can only ever compare {@code ""} — this makes
     * such an assertion able to fail (added for {@code ClientConflictOverrideIT}, backend-qa LOW 2026-11-14).
     */
    public String nameMaster(UUID masterId) {
        String firstName = "fn" + UUID.randomUUID().toString().substring(0, 8);
        String lastName = "ln" + UUID.randomUUID().toString().substring(0, 8);
        jdbcTemplate.update(
                "UPDATE users SET first_name = ?, last_name = ? WHERE id = (SELECT user_id FROM masters WHERE id = ?)",
                firstName, lastName, masterId);
        return firstName + " " + lastName;
    }

    public UUID createIndependentMasterService(UUID masterId) {
        return createIndependentMasterService(masterId, "Test Service");
    }

    /**
     * Same as {@link #createIndependentMasterService(UUID)} but with a caller-chosen service NAME.
     *
     * <p>Added for {@code com.beautica.notification.MultiServiceNotificationIT}: the no-arg variant
     * hardcodes {@code 'Test Service'}, so a three-service visit seeded through it gives all three
     * items the SAME name — an assertion that "every service of the visit is named in the e-mail"
     * would then pass verbatim against the very bug it exists to catch (only the lead service is
     * rendered, three times over). A fixture value that cannot move the assertion is not a fixture,
     * it is a false pass. Every other caller keeps the old constant through the delegate above.
     */
    public UUID createIndependentMasterService(UUID masterId, String serviceName) {
        return createIndependentMasterService(masterId, serviceName, 60);
    }

    /**
     * Same as {@link #createIndependentMasterService(UUID, String)} but with a caller-chosen
     * {@code base_duration_minutes}.
     *
     * <p>Added for {@code ProviderNearNowRescheduleIT}, whose whole fixture design turns on the
     * service being SHORT: a near-now target must leave room for the booked block to end before the
     * working interval's 23:59 close, and the 60-minute default makes that impossible for any target
     * after 22:59 — i.e. it would make the suite fail for an hour of every day. The DB constraint is
     * {@code base_duration_minutes > 0} (V80), so any positive value is legal here; Bean Validation's
     * {@code @Min(5)} guards the API surface, not this direct insert. Every other caller keeps the
     * 60-minute default through the delegate above.
     */
    public UUID createIndependentMasterService(UUID masterId, String serviceName, int durationMinutes) {
        // owner_id is the masters.id — the production ownership rule for an INDEPENDENT_MASTER
        // definition (ServiceCatalogService#addIndependentMasterService, MasterBookabilitySql). It
        // used to be users.id, which no production path writes and the bookability gate rejects.
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, "
                        + "base_duration_minutes, base_price, buffer_minutes_after, is_active, created_at, updated_at) "
                        + "VALUES (?, 'INDEPENDENT_MASTER', ?, ?, ?, ?, 500.00, 0, true, NOW(), NOW())",
                serviceDefId, masterId, serviceName,
                resolveUnusedServiceTypeId("INDEPENDENT_MASTER", masterId), durationMinutes);
        UUID masterServiceId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, true, NOW(), NOW())",
                masterServiceId, masterId, serviceDefId);
        return masterServiceId;
    }

    /** Resolves a real, selectable {@code service_types.id} (V111 made this column NOT NULL). */
    UUID resolveServiceTypeId() {
        return jdbcTemplate.queryForObject(
                "SELECT st.id FROM service_types st "
                        + "JOIN platform_categories pc ON pc.name = st.platform_category_name "
                        + "WHERE st.is_active = TRUE AND pc.active = TRUE AND pc.status = 'APPROVED' "
                        + "ORDER BY st.name_uk LIMIT 1",
                UUID.class);
    }

    /**
     * Resolves a real, selectable {@code service_types.id} that {@code (ownerType, ownerId)} does
     * NOT already hold an ACTIVE {@code service_definitions} row for.
     *
     * <p><b>Why this exists.</b> V233 keeps
     * {@code ux_service_def_owner_type_duration_name_active} — a partial UNIQUE index on
     * {@code (owner_type, owner_id, service_type_id, base_duration_minutes, lower(btrim(name)))
     * WHERE is_active} (it replaced V121's per-type index). {@link
     * #resolveServiceTypeId()} is deterministic ({@code ORDER BY st.name_uk LIMIT 1}), so every
     * definition seeded for one owner through it collided on the SAME type: the second insert for
     * a master now raises a unique violation. Seeding a multi-service owner is a legitimate,
     * widespread fixture need across the 26.x IT family (a serviceId filter needs two services to
     * filter BETWEEN, a per-row statement gate needs a distinct service per booking), so the fix
     * belongs here rather than in each caller.
     *
     * <p>Deliberately a {@code NOT EXISTS} against live rows rather than an in-memory
     * counter/OFFSET: it is stateless (correct no matter how many fixture instances a test builds),
     * it mirrors the invariant it is dodging exactly, and it degenerates to the SAME type
     * {@link #resolveServiceTypeId()} returns on an owner's first service — so single-service
     * fixtures keep their previous, deterministic behaviour.
     *
     * <p>Note the query is only sound because the caller INSERTs the definition before asking
     * again; every fixture here does. It throws (empty result) rather than silently reusing a type
     * if an owner ever exhausts the ~20 seeded selectable types — a loud failure, not a 409.
     */
    UUID resolveUnusedServiceTypeId(String ownerType, UUID ownerId) {
        return jdbcTemplate.queryForObject(
                "SELECT st.id FROM service_types st "
                        + "JOIN platform_categories pc ON pc.name = st.platform_category_name "
                        + "WHERE st.is_active = TRUE AND pc.active = TRUE AND pc.status = 'APPROVED' "
                        + "AND NOT EXISTS (SELECT 1 FROM service_definitions sd "
                        + "                WHERE sd.owner_type = ? AND sd.owner_id = ? "
                        + "                  AND sd.service_type_id = st.id AND sd.is_active = TRUE) "
                        + "ORDER BY st.name_uk LIMIT 1",
                UUID.class, ownerType, ownerId);
    }

    public String tokenFor(String email) throws Exception {
        ResponseEntity<String> resp = restTemplate.postForEntity(
                "/api/v1/auth/login", new LoginRequest(email, TEST_PASSWORD), String.class);
        assertThat(resp.getStatusCode()).as("login must succeed for %s", email).isEqualTo(HttpStatus.OK);
        return objectMapper.readValue(resp.getBody(), new TypeReference<ApiResponse<AuthResponse>>() {})
                .data().accessToken();
    }

    public HttpHeaders bearerHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    List<UUID> extractIds(JsonNode root) {
        List<UUID> ids = new ArrayList<>();
        for (JsonNode row : root.path("data").path("data")) {
            ids.add(UUID.fromString(row.path("id").asText()));
        }
        return ids;
    }

    /**
     * Bundle of a seeded salon graph so tests can address the owner, its salon, and its master.
     *
     * <p>Widened from package-private to {@code public} (with {@link #createSalon(String)}) for
     * {@code com.beautica.master.MasterDetachmentContractIT}, which needs a real {@code salons} row
     * to hang a salon-scoped review off. Reused rather than re-inlined per the REUSE-FIRST rule —
     * a fourth hand-rolled "INSERT INTO salons" is exactly how these fixtures drift.
     */
    public record SalonFixture(UUID salonId, String ownerEmail, UUID masterId, String masterEmail) {}

    public SalonFixture createSalon(String ownerEmail) {
        UUID ownerId = createUser(ownerEmail, "SALON_OWNER", null);
        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, is_active, created_at, updated_at, city_id) "
                        + "VALUES (?, ?, ?, true, NOW(), NOW(), ?)",
                salonId, ownerId, "Salon-" + salonId, testCityId());

        String masterEmail = "salon-master-" + System.nanoTime() + "@beautica.test";
        UUID masterUserId = createUser(masterEmail, "SALON_MASTER", salonId);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'SALON_MASTER', true, NOW(), NOW())",
                masterId, masterUserId, salonId);
        return new SalonFixture(salonId, ownerEmail.toLowerCase(Locale.ROOT), masterId, masterEmail);
    }

    // ── visit (appointment) fixtures ─────────────────────────────────────────
    //
    // Extracted here per the Q4 "extraction overdue" threshold: AppointmentReviewIT and
    // AppointmentTransitionIT each carried a byte-identical addWorkingHoursForEveryDay plus a
    // near-identical "create master + client + N services + post POST /appointments" block that
    // differed only in the generated email prefix, the service count, and how many of the
    // resulting ids each suite happened to keep. The record below is the UNION of the two local
    // {@code Visit} records, so both call sites read the accessors they already used.
    //
    // NOT moved: each suite's own assertion/inspection helpers (childIdsOf, itemStatus,
    // postVisitRaw, patchServiceDecline, …) — those are genuinely suite-specific and force-merging
    // them would couple two unrelated test surfaces.

    private static final String APPOINTMENTS_URL = "/api/v1/appointments";

    /**
     * A created CONFIRMED visit plus every id/token either caller needs to drive and inspect it —
     * the union of the two local {@code Visit} records this replaces.
     */
    public record VisitFixture(UUID id, String clientToken, UUID clientId, UUID masterId, String masterToken) {}

    /**
     * Creates an INDEPENDENT_MASTER + CLIENT and posts a CONFIRMED visit of {@code serviceCount}
     * chained services through the REAL {@code POST /appointments} endpoint — the one the mobile app
     * uses for EVERY booking. {@code serviceCount == 1} is deliberately supported and is the
     * dominant production shape: {@code CreateAppointmentRequest.masterServiceIds} is
     * {@code @NotEmpty}, not {@code size > 1}, so a single-service booking still gets a full
     * Appointment header with {@code bookings.appointment_id} set.
     *
     * @param emailPrefix per-suite, per-test discriminator woven into the generated emails (e.g.
     *                    {@code "appt-rev-sibling"}) so concurrent suites never collide on the
     *                    users unique index
     */
    public VisitFixture createConfirmedVisit(String emailPrefix, int serviceCount) throws Exception {
        return createConfirmedVisit(
                emailPrefix, Collections.nCopies(serviceCount, "Test Service"));
    }

    /**
     * Same as {@link #createConfirmedVisit(String, int)} but with one caller-chosen service NAME per
     * chained item — see {@link #createIndependentMasterService(UUID, String)} for why a
     * notification test cannot use the shared {@code 'Test Service'} constant. The visit is chained
     * in list order, and {@code POST /appointments} preserves that order, so
     * {@code serviceNames.get(0)} is the visit's lead service.
     */
    public VisitFixture createConfirmedVisit(String emailPrefix, List<String> serviceNames) throws Exception {
        String masterEmail = emailPrefix + "-master-" + System.nanoTime() + "@beautica.test";
        UUID masterId = createIndependentMaster(masterEmail);
        String clientEmail = emailPrefix + "-client-" + System.nanoTime() + "@beautica.test";
        UUID clientId = createUser(clientEmail, "CLIENT", null);
        List<UUID> serviceIds = new ArrayList<>(serviceNames.size());
        for (String serviceName : serviceNames) {
            serviceIds.add(createIndependentMasterService(masterId, serviceName));
        }
        addWorkingHoursForEveryDay(masterId);
        String clientToken = tokenFor(clientEmail);
        String masterToken = tokenFor(masterEmail);

        ZonedDateTime startsAt = ZonedDateTime.now(TimeZones.KYIV)
                .plusDays(2).withHour(10).withMinute(0).withSecond(0).withNano(0);
        // Body via ObjectMapper (§Q16) rather than string concatenation, so a fixture value can
        // never silently corrupt the JSON.
        String body = objectMapper.writeValueAsString(Map.of(
                "masterId", masterId.toString(),
                "masterServiceIds", serviceIds.stream().map(UUID::toString).toList(),
                "startsAt", startsAt.toOffsetDateTime().toString()));
        HttpHeaders headers = bearerHeaders(clientToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> created = restTemplate.exchange(
                APPOINTMENTS_URL, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        assertThat(created.getStatusCode())
                .as("visit setup must succeed — body: %s", created.getBody())
                .isEqualTo(HttpStatus.CREATED);
        JsonNode data = objectMapper.readTree(created.getBody()).path("data");

        return new VisitFixture(
                UUID.fromString(data.path("id").asText()), clientToken, clientId, masterId, masterToken);
    }

    /**
     * Drops the outbox rows a visit CREATE enqueues, so a transition suite's STATUS_CHANGED
     * assertions measure only what the TRANSITION under test enqueued.
     *
     * <p>Creating a visit enqueues two rows against its lead booking — {@code NEW_BOOKING} for the
     * provider and {@code STATUS_CHANGED} for the client's «Бронювання підтверджено» — exactly the
     * pair the single-service create path has always enqueued
     * ({@code BookingService#doCreateBooking}). Create-time cardinality is owned by
     * {@code AppointmentCreateIT} and {@code MultiServiceNotificationIT}, which assert it directly;
     * counting it in a transition suite would silently inflate every assertion there.
     *
     * <p>Extracted here (Q4 two-occurrence threshold) from the byte-identical private copies
     * {@code AppointmentTransitionIT} and {@code BookingAppointmentChildTransitionGuardIT} each
     * grew in the same commit — a third copy is exactly how these drift.
     */
    public void dropCreateTimeNotifications(UUID appointmentId) {
        jdbcTemplate.update(
                "DELETE FROM notification_outbox WHERE aggregate_id IN "
                        + "(SELECT id FROM bookings WHERE appointment_id = ?)",
                appointmentId);
    }

    /**
     * Phase 475 — completes every still-CONFIRMED service of a visit, one by one, through
     * {@code PATCH /appointments/{id}/services/{bookingId}/complete} (the whole-visit complete route was
     * removed). The last completion collapses the header to {@code COMPLETED} and fires the visit's
     * single review prompt. Asserts every call returns 204 so a caller's later assertions are never
     * vacuous.
     */
    public void completeEveryService(UUID appointmentId, String providerToken) {
        List<UUID> itemIds = jdbcTemplate.queryForList(
                "SELECT id FROM bookings WHERE appointment_id = ? AND status = 'CONFIRMED' ORDER BY starts_at, id",
                UUID.class, appointmentId);
        assertThat(itemIds).as("visit %s must have a CONFIRMED service to complete", appointmentId).isNotEmpty();
        for (UUID itemId : itemIds) {
            ResponseEntity<String> resp = restTemplate.exchange(
                    "/api/v1/appointments/" + appointmentId + "/services/" + itemId + "/complete",
                    HttpMethod.PATCH, new HttpEntity<>(bearerHeaders(providerToken)), String.class);
            assertThat(resp.getStatusCode())
                    .as("per-service complete of %s must succeed — body: %s", itemId, resp.getBody())
                    .isEqualTo(HttpStatus.NO_CONTENT);
        }
    }

    /**
     * Open-ended weekly schedule with all seven ISO weekdays 08:00–20:00 so a near-future visit can
     * be booked on any day.
     */
    public void addWorkingHoursForEveryDay(UUID masterId) {
        UUID scheduleId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO weekly_schedules (id, master_id, valid_from, valid_to) "
                        + "VALUES (?, ?, DATE '2020-01-01', NULL)",
                scheduleId, masterId);
        for (int day = 1; day <= 7; day++) {
            jdbcTemplate.update(
                    "INSERT INTO working_intervals (id, schedule_id, day_of_week, start_time, end_time) "
                            + "VALUES (?, ?, ?, '08:00', '20:00')",
                    UUID.randomUUID(), scheduleId, day);
        }
    }

    /**
     * Widened from package-private to {@code public} (mirroring {@link #createSalon(String)}'s own
     * precedent, this class's javadoc) for {@code com.beautica.notification.inapp
     * .NotificationFeedRealWritePathIT} — phase 334 QA follow-up, which composes a real salon
     * booking write path with the real read API and lives outside {@code com.beautica.booking} for
     * the same reason {@code InAppNotificationDeletionLifecycleIT} does (package by FEATURE, not by
     * fixture ownership).
     */
    public UUID createSalonService(UUID salonId, UUID masterId) {
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, "
                        + "base_duration_minutes, base_price, buffer_minutes_after, is_active, created_at, updated_at) "
                        + "VALUES (?, 'SALON', ?, 'Test Service', ?, 60, 500.00, 0, true, NOW(), NOW())",
                serviceDefId, salonId, resolveUnusedServiceTypeId("SALON", salonId));
        UUID masterServiceId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, true, NOW(), NOW())",
                masterServiceId, masterId, serviceDefId);
        return masterServiceId;
    }
}
