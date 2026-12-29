package com.beautica.search;

import com.beautica.support.BookableMasterSeeder;
import com.beautica.AbstractIntegrationTest;
import com.beautica.location.DiscoveryLocationResolver;
import com.beautica.search.dto.LocationFilter;
import com.beautica.search.dto.MasterSearchRequest;
import com.beautica.search.dto.SalonSearchRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 10.9 — Step 3 search-rework regression + forward-compat (M2/M3) seam
 * contract.
 *
 * <p>{@code SearchServiceTest} pins the generated-SQL <em>shape</em> at the
 * mock level and {@code SearchIntegrationTest} pins general end-to-end search,
 * but neither owns the three things Phase 10.9 Step 3 calls out by name:
 *
 * <ul>
 *   <li><b>The "Київ ≠ Киев ≠ kyiv" regression.</b> The original bug was an
 *       exact string-equality filter on the un-normalised free-text
 *       {@code users.city}/{@code salons.city} VARCHAR columns. A provider was
 *       discoverable only if the searcher typed the city byte-identically to
 *       however the row happened to store it. This proves the FK path makes a
 *       provider discoverable purely by its taxonomy {@code city_id} <em>no
 *       matter what arbitrary free-text the legacy column holds</em> — the
 *       string path is gone, end-to-end through HTTP.</li>
 *   <li><b>M2 seam call-site.</b> Discovery locality is obtained exclusively
 *       through {@link DiscoveryLocationResolver}; {@code SearchService} never
 *       reads {@code district_id} directly to decide the filter. Asserted two
 *       ways: behaviourally (a {@code @MockitoSpyBean} resolver is invoked on every
 *       search) and structurally (the {@code SearchService} source contains no
 *       district-branching outside the seam call).</li>
 *   <li><b>M3 DTO-is-object.</b> The request location filter is a structured
 *       growable object, not flat scalars, so a future Part B {@code radius} is
 *       additive. Asserted reflectively against {@link LocationFilter} and its
 *       nesting in both request DTOs.</li>
 * </ul>
 *
 * <p>Plus the multi-salon strand of Step 3: a {@code SALON_MASTER} employed at
 * two salons in two different districts is discoverable under <em>both</em>
 * districts (the salon-link locality resolves per employment row, never
 * denormalised).
 *
 * <p>{@link AbstractIntegrationTest#cleanDb()} does not truncate the taxonomy,
 * so seeded reference data is stable across tests.
 */
@DisplayName("Phase 10.9 — search-rework regression + M2/M3 seam (Step 3)")
class SearchReworkRegressionTest extends AbstractIntegrationTest {

    private static final String MASTERS_URL = "/api/v1/search/masters";
    private static final String SALONS_URL = "/api/v1/search/salons";

    /**
     * Source-file path for the M2 call-site structural assertion. Mirrors the
     * established repo pattern (see {@code VerificationSecurityGuardTest}):
     * {@code user.dir} is the module root under Gradle test execution.
     */
    private static final Path SEARCH_SERVICE_SOURCE =
            Paths.get(System.getProperty("user.dir"))
                    .resolve("src/main/java/com/beautica/search/service/SearchService.java");

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    /**
     * Real bean, observed. Proves the M2 seam is on the call path for every
     * search without altering its behaviour — a regression that bypassed the
     * resolver to read {@code district_id}/{@code city_id} directly would make
     * these {@code verify} calls fail.
     */
    @MockitoSpyBean
    private DiscoveryLocationResolver discoveryLocationResolver;

    private static HttpEntity<Void> anonymous() {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        return new HttpEntity<>(headers);
    }

    private UUID districtIdInCity(String cityNameUk, int index) {
        return jdbcTemplate.queryForObject(
                "SELECT cd.id FROM city_districts cd "
                        + "JOIN cities c ON c.id = cd.city_id "
                        // settlement_type = 'CITY' drops the namesake VILLAGES Phase 325
                        // imported («Київ» in Миколаївська, «Львів» in Дніпропетровська),
                        // which sort FIRST by katotth_code and carry no districts.
                        + "WHERE c.name_uk = ? AND c.settlement_type = 'CITY' "
                        + "ORDER BY cd.katotth_code OFFSET ? LIMIT 1",
                UUID.class, cityNameUk, index);
    }

    // ── The "Київ ≠ Киев ≠ kyiv" regression (string path is gone) ─────────────

    @Test
    @DisplayName("regression — a salon is found by its taxonomy city_id even though its legacy free-text city holds the Russian spelling 'Киев' (old AND city = :city path is gone)")
    void should_findSalonByCityId_regardlessOfLegacyFreeTextSpelling() throws Exception {
        UUID kyivCityId = majorCityIdByName("Київ");

        // The salon's legacy free-text column is the WRONG spelling on purpose
        // ("Киев" — Russian; the old code did `WHERE city = :city` so a Київ
        // searcher would never have matched). Discovery is the FK now.
        UUID ownerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                ownerId, "regr-owner-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest");
        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, city, region, city_id, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'Киев', 'kyiv-oblast-RU', ?, true, NOW(), NOW())",
                salonId, ownerId, "RegressionSalon", kyivCityId);
        // Discoverable only with >=1 bookable master (MasterBookabilitySql, 2026-10-05).
        BookableMasterSeeder.addBookableSalonMaster(jdbcTemplate, salonId);

        // Search by the taxonomy city_id of "Київ". Pre-fix this returned 0
        // (free-text "Київ" != stored "Киев"); post-fix the FK matches.
        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + kyivCityId + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode page = objectMapper.readTree(response.getBody()).path("data");
        assertThat(page.path("totalElements").asLong())
                .as("FK discovery must find the salon by city_id regardless of the "
                        + "arbitrary legacy free-text spelling — the broken string-"
                        + "equality path ('Київ' != 'Киев' != 'kyiv') is gone")
                .isEqualTo(1L);
        assertThat(page.path("data").get(0).path("name").asText())
                .isEqualTo("RegressionSalon");
        assertThat(page.path("data").get(0).path("cityLabel").asText())
                .as("the resolved label is the taxonomy name_uk ('Київ'), never "
                        + "the dirty free-text column")
                .isEqualTo("Київ");
    }

    @Test
    @DisplayName("regression — an INDEPENDENT_MASTER is found by city_id even though its user-row legacy city is an arbitrary free-text spelling (FK discovery, not the old string path)")
    void should_findMasterByCityId_regardlessOfLegacyUserRowSpelling() throws Exception {
        UUID kyivCityId = majorCityIdByName("Київ");

        // Phase 19.7: /search/masters returns INDEPENDENT_MASTER only. The
        // "Київ ≠ Киев ≠ kyiv" regression under test is role-agnostic — it is
        // about FK discovery beating the removed free-text-equality path. The
        // independent master's user-row free-text city is a deliberately wrong
        // spelling; only the FK city_id makes it discoverable.
        UUID masterUserId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, city, city_id, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'INDEPENDENT_MASTER', 'KYIV-typo', ?, true, true)",
                masterUserId, "regr-master-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest", kyivCityId);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, master_type, avg_rating, review_count, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, 'INDEPENDENT_MASTER', 4.5::numeric, 1, true, NOW(), NOW())",
                masterId, masterUserId);
        BookableMasterSeeder.makeIndependentBookable(jdbcTemplate, masterId);

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + kyivCityId + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("the arbitrary free-text spelling on the user row must not matter — "
                        + "FK discovery via the user-row city_id is the only path")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText())
                .isEqualTo(masterId.toString());
    }

    // ── M2 seam: discovery goes through the resolver, never reads FK directly ─

    @Test
    @DisplayName("M2 — every master & salon search routes locality through DiscoveryLocationResolver.resolveFilter (seam is on the call path)")
    void should_invokeResolverSeam_when_searchPerformed() {
        Mockito.clearInvocations(discoveryLocationResolver);
        UUID kyivCityId = majorCityIdByName("Київ");

        restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + kyivCityId + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);
        restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + kyivCityId + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        // The seam is the ONLY way locality enters the query layer. A
        // regression that read location.districtId()/cityId() to branch the
        // filter directly (bypassing Part B's swap point) would never call
        // resolveFilter and this verify would fail.
        Mockito.verify(discoveryLocationResolver, Mockito.atLeast(2))
                .resolveFilter(Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("M2 — SearchService source never branches on district_id outside the resolver seam (call-site architecture assertion)")
    void should_notReadDistrictIdDirectly_inSearchServiceSource() throws Exception {
        // Structural guard complementing the behavioural spy: the production
        // class must obtain locality only via the seam. The SQL string may
        // still NAME the FK columns to express the predicate (that is the
        // query, not the decision), but there must be no Java-level branch
        // such as `request.location().districtId() != null` deciding the
        // filter — that decision is the resolver's job (Part B swap point).
        String source = Files.readString(SEARCH_SERVICE_SOURCE);

        // The only legitimate place the raw selection is touched is the single
        // seam call `discoveryLocationResolver.resolveFilter(location.cityId(),
        // location.districtId())`. Strip that one line, then assert no other
        // `location.districtId()` / `.districtId() != null` decision remains.
        String withoutSeamCall = source.replaceAll(
                "discoveryLocationResolver\\.resolveFilter\\([^;]*\\);", "");

        assertThat(withoutSeamCall)
                .as("SearchService must not read LocationFilter.districtId() to "
                        + "decide the filter anywhere except the single M2 "
                        + "resolveFilter(...) seam call — Part B swaps the resolver, "
                        + "not this class")
                .doesNotContain("location.districtId()")
                .doesNotContain("location().districtId()")
                .doesNotContain("request.location().districtId()");
        assertThat(source)
                .as("the seam call itself must be present (the resolver is the "
                        + "only locality decision point)")
                .contains("discoveryLocationResolver.resolveFilter(");
    }

    // ── M3 — request location filter is a structured growable object ──────────

    @Test
    @DisplayName("M3 — LocationFilter is a record OBJECT (not flat scalars) nested under both request DTOs so a future radius is additive")
    void should_modelLocationAsGrowableObject_when_inspectingRequestDtos() throws Exception {
        assertThat(LocationFilter.class.isRecord())
                .as("the location filter must be a structured record object — Part B "
                        + "grows it additively with lat/lng/radius without reshaping "
                        + "the request again (M3)")
                .isTrue();

        // It is nested as a single `location` component on BOTH request DTOs —
        // not two flat top-level cityId/districtId scalars on the request.
        for (Class<?> requestDto : List.of(MasterSearchRequest.class, SalonSearchRequest.class)) {
            assertThat(requestDto.isRecord()).isTrue();

            List<RecordComponent> components = List.of(requestDto.getRecordComponents());
            assertThat(components)
                    .as("%s must carry a single nested `location` LocationFilter "
                            + "object, never flat cityId/districtId scalars",
                            requestDto.getSimpleName())
                    .anySatisfy(c -> {
                        assertThat(c.getName()).isEqualTo("location");
                        assertThat(c.getType()).isEqualTo(LocationFilter.class);
                    });
            assertThat(components)
                    .as("%s must NOT expose flat top-level cityId/districtId — that "
                            + "is the non-growable shape M3 forbids",
                            requestDto.getSimpleName())
                    .noneSatisfy(c -> assertThat(c.getName())
                            .isIn("cityId", "districtId"));
        }

        // Documented forward-compat: a Part B `radius` (or lat/lng) is purely
        // additive — appending a component to LocationFilter does not change
        // the cityId/districtId contract callers already use. We assert the
        // CURRENT shape is exactly the two FK ids so that an additive Part B
        // change is reviewable as additive (a removed/renamed field would fail
        // here, surfacing a non-additive — i.e. breaking — change).
        assertThat(List.of(LocationFilter.class.getRecordComponents()))
                .extracting(RecordComponent::getName)
                .as("Part A LocationFilter is exactly {cityId, districtId}; Part B "
                        + "ADDS radius/lat/lng — this list growing is fine, a name "
                        + "changing is a breaking (non-additive) regression")
                .containsExactly("cityId", "districtId");
    }

    // ── Multi-salon (2.11–2.14): one owner, two salons, two districts ─────────

    @Test
    @DisplayName("multi-salon (Phase 19.7) — one owner's two salons sit in two districts; both salons' employed SALON_MASTERs are EXCLUDED from /search/masters (salon-page only); an INDEPENDENT_MASTER in district A is still discoverable")
    void should_excludeSalonMastersButDiscoverIndependent_acrossOwnerSalons() throws Exception {
        // The Beautica model (V4: masters.user_id UNIQUE) is one masters row per
        // user — a master belongs to exactly one salon. "Multi-salon"
        // (phases 2.11–2.14) means a SALON_OWNER owning several salons. Pre-19.7
        // each salon's employed SALON_MASTER was discoverable on /search/masters
        // under its own salon's district. Phase 19.7 (decision 7) restricts the
        // public master grid to INDEPENDENT_MASTER only: both employed
        // SALON_MASTERs must now be absent (they are reached via the salon page),
        // while an independent master in district A is still discovered via its
        // own user-row locality. This pins that the role predicate lives on both
        // the data and the count path across a multi-salon owner context.
        UUID kyivCityId = majorCityIdByName("Київ");
        UUID districtA = districtIdInCity("Київ", 0);
        UUID districtB = districtIdInCity("Київ", 1);

        UUID ownerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                ownerId, "ms-owner-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest");

        UUID salonMasterInA = seedSalonWithMaster(ownerId, kyivCityId, districtA, "SalonInDistrictA");
        UUID salonMasterInB = seedSalonWithMaster(ownerId, kyivCityId, districtB, "SalonInDistrictB");
        UUID independentInA = seedIndependentMasterInDistrict(kyivCityId, districtA);

        ResponseEntity<String> underA = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + kyivCityId
                        + "&location.districtId=" + districtA + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);
        ResponseEntity<String> underB = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + kyivCityId
                        + "&location.districtId=" + districtB + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode pageA = objectMapper.readTree(underA.getBody()).path("data");
        JsonNode pageB = objectMapper.readTree(underB.getBody()).path("data");

        assertThat(pageA.path("totalElements").asLong())
                .as("district A: only the INDEPENDENT_MASTER is discoverable — the employed SALON_MASTER is excluded")
                .isEqualTo(1L);
        assertThat(pageA.path("data").get(0).path("masterId").asText())
                .isEqualTo(independentInA.toString());

        assertThat(pageB.path("totalElements").asLong())
                .as("district B: the employed SALON_MASTER is excluded and there is no independent master there — zero results")
                .isZero();

        // Neither employed SALON_MASTER may ever surface on the public grid.
        for (JsonNode row : pageA.path("data")) {
            assertThat(row.path("masterId").asText())
                    .as("salon-A's SALON_MASTER must never appear")
                    .isNotEqualTo(salonMasterInA.toString());
        }
        for (JsonNode row : pageB.path("data")) {
            assertThat(row.path("masterId").asText())
                    .as("salon-B's SALON_MASTER must never appear")
                    .isNotEqualTo(salonMasterInB.toString());
        }
    }

    // ── Anti-Bug audit LOW-1 — legacy city-less salon must not leak a ────────
    // ── salon-employed master's own locality onto discovery ─────────────────

    @Test
    @DisplayName("Anti-Bug LOW-1 — a salon with no district_id (a legitimate state — districtless "
            + "cities exist — the DB no longer permits a null city_id at all as of V150) never "
            + "resurrects its employed SALON_MASTER on /search/masters via the master's own personal "
            + "city/district, even though the DISCOVERY_CITY_EXPR/DISCOVERY_DISTRICT_EXPR COALESCE is "
            + "data-independent of salon.city_id — the u.role = 'INDEPENDENT_MASTER' predicate is the "
            + "actual guard, not the salon's locality data")
    void should_neverSurfaceSalonMasterUnderOwnPersonalLocality_when_salonIsCityLess() throws Exception {
        UUID ownerPersonalCity = majorCityIdByName("Київ");
        UUID ownerPersonalDistrict = districtIdInCity("Київ", 0);
        // The salon's OWN real city — deliberately NOT Kyiv, so a search scoped to the master's
        // personal city/district can only return this master if the (broken) guard fell through
        // to the master's own row instead of the salon's.
        UUID salonOwnCity = testCityId();

        UUID ownerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                ownerId, "ms-cityless-owner-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest");

        // salons.city_id is DB-level NOT NULL as of V150 ("a salon must always have a city"), so
        // the legacy "both city_id and district_id NULL" premise this test used to seed is no
        // longer constructible — that INSERT would now throw a DataIntegrityViolationException.
        // district_id alone stays genuinely nullable (cities without urban districts, e.g.
        // Vinnytsia — see LocalityWriteValidator), which is exactly what is seeded here: a real
        // city, no district. The invariant under test — a SALON_MASTER's discovery locality is
        // never sourced from their own personal city/district — is unaffected by which locality
        // field is missing; the master's personal Kyiv city/district below is still a DIFFERENT
        // city than the salon's own, so the assertion is just as sharp as when city_id was null.
        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, city_id, district_id, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, NULL, true, NOW(), NOW())",
                salonId, ownerId, "DistrictlessSalon", salonOwnCity);

        // Worst-case simulation: the employed SALON_MASTER's OWN user row carries a real
        // personal city/district. The live write path (UserService.applyLocality) never
        // lets a SALON_MASTER set this, but the DB column itself has no CHECK preventing
        // it — seeded directly here to prove the search guard does not depend on that
        // write-path discipline holding.
        UUID masterUserId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, city_id, district_id, "
                        + "is_active, email_verified) VALUES (?, ?, ?, 'SALON_MASTER', ?, ?, ?, true, true)",
                masterUserId, "ms-cityless-master-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest", salonId, ownerPersonalCity, ownerPersonalDistrict);

        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, "
                        + "is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'SALON_MASTER', 4.5::numeric, 2, true, NOW(), NOW())",
                masterId, masterUserId, salonId);
        // Bookable, so the exclusion below is the role/locality rule under test, not bookability.
        BookableMasterSeeder.makeBookable(jdbcTemplate, salonId, masterId);

        ResponseEntity<String> underPersonalDistrict = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + ownerPersonalCity
                        + "&location.districtId=" + ownerPersonalDistrict + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode page = objectMapper.readTree(underPersonalDistrict.getBody()).path("data");

        assertThat(page.path("totalElements").asLong())
                .as("the SALON_MASTER's own personal city/district must never resurface them on the "
                        + "public grid — discovery is keyed on the SALON's own locality, not the "
                        + "employed master's personal one, regardless of which salon locality field "
                        + "(here, district_id) happens to be unset")
                .isZero();
    }

    /**
     * Seeds one salon (under {@code ownerId}) stamped with the given
     * city/district FK and one employed SALON_MASTER + masters row. Returns the
     * {@code masters.id}. Under Phase 19.7 this master is reachable only via the
     * salon page, never via {@code /search/masters}.
     */
    private UUID seedSalonWithMaster(UUID ownerId, UUID cityId, UUID districtId, String salonName) {
        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, city, city_id, district_id, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'Kyiv', ?, ?, true, NOW(), NOW())",
                salonId, ownerId, salonName, cityId, districtId);

        UUID masterUserId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'SALON_MASTER', ?, true, true)",
                masterUserId, "ms-master-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest", salonId);

        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'SALON_MASTER', 4.7::numeric, 3, true, NOW(), NOW())",
                masterId, masterUserId, salonId);
        // Bookable: the salon must be discoverable, and an excluded SALON_MASTER must be excluded
        // for its role, not for lacking services/hours (MasterBookabilitySql, 2026-10-05).
        BookableMasterSeeder.makeBookable(jdbcTemplate, salonId, masterId);
        return masterId;
    }

    /**
     * Seeds an INDEPENDENT_MASTER (no salon) whose own user row carries the
     * city + district FK. The {@code COALESCE(sal.*, u.*)} discovery-locality
     * expression falls through to the user row.
     */
    private UUID seedIndependentMasterInDistrict(UUID cityId, UUID districtId) {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, city_id, district_id, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'INDEPENDENT_MASTER', ?, ?, true, true)",
                userId, "ms-indep-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest", cityId, districtId);

        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, master_type, avg_rating, review_count, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, 'INDEPENDENT_MASTER', 4.2::numeric, 1, true, NOW(), NOW())",
                masterId, userId);
        BookableMasterSeeder.makeIndependentBookable(jdbcTemplate, masterId);
        return masterId;
    }

}
