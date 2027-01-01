package com.beautica.search;

import org.springframework.http.HttpEntity;
import com.beautica.auth.Role;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.support.BookableMasterSeeder;
import com.beautica.AbstractIntegrationTest;
import com.beautica.search.dto.LocationFilter;
import com.beautica.search.dto.MasterSearchRequest;
import com.beautica.search.dto.MasterSearchResult;
import com.beautica.search.service.SearchService;
import com.beautica.support.ClientIpHeaders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Full-stack integration coverage for {@code GET /api/v1/search/{masters,salons}}.
 *
 * <p>Drives the real {@code SearchService} → native SQL → Postgres pipeline so
 * the {@code GROUP BY ... HAVING} count contract is exercised end-to-end. The
 * carryover scenarios (active-flag exclusions, HAVING-aware count) are the
 * regression net flagged by Phase 6.3 QA in {@code docs/backlog.md}.</p>
 *
 * <p><b>Why no auth helpers:</b> the endpoints under test are
 * {@code permitAll()} per {@code SecurityConfig}. Tests issue raw GETs without
 * bearer tokens — that's the feature. The single {@code _withNoAuth_} test
 * documents that coverage explicitly.</p>
 */
@DisplayName("Search — full-flow integration")
class SearchIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    private static final Logger log = LoggerFactory.getLogger(SearchIntegrationTest.class);
    private static final String MASTERS_URL = "/api/v1/search/masters";
    private static final String SALONS_URL = "/api/v1/search/salons";

    // ── Phase 20.1–20.3 — per-service filter fixtures ────────────────────────
    // Two real, Flyway-seeded (V75/V81) platform service-type slugs with
    // distinctive, collision-free Ukrainian display names. Matching is FK-only:
    // a slug resolves to its service_type_id and a service_definition qualifies
    // only when its service_type_id FK equals it. The former name-substring
    // fallback was removed (it produced false positives — a type name_uk is a
    // substring of unrelated service names); NULL-FK legacy rows are recovered by
    // the deferred Phase 20.4 backfill, not by name.
    private static final String SLUG_A = "hair-treatment-keratin";   // name_uk "Кератин"
    private static final String NAME_UK_A = "Кератин";
    private static final String SLUG_B = "injection-mesotherapy";    // name_uk "Мезотерапія"

    // ── Substring-name false-positive regression pair (V75 seed vocabulary) ──────
    // The reported bug: the match predicate carried a substring fallback
    // (service_type_id = :stId OR name ILIKE '%<searched type name_uk>%'). Because a
    // service-type name_uk is a substring of another type's real service name, that
    // fallback returned providers that do not offer the searched type (149 salons vs
    // 26 correct — 123 false positives). "brows-correction" seeds name_uk "Корекція"
    // (bound as '%Корекція%' on the old code); "beard-correction" seeds name_uk
    // "Корекція бороди" — a real service literally named that CONTAINS "Корекція",
    // so the old ILIKE branch matched it even though its FK is beard, not brows.
    private static final String SLUG_SEARCH = "brows-correction";        // name_uk "Корекція"
    private static final String NAME_UK_SEARCH = "Корекція";
    private static final String SLUG_SUBSTRING_SIBLING = "beard-correction"; // name_uk "Корекція бороди"
    private static final String NAME_SUBSTRING_SIBLING = "Корекція бороди";   // CONTAINS "Корекція"
    private static final String NAME_TRUE_POSITIVE = "Корекція брів";         // genuine brows service

    @org.springframework.boot.test.web.server.LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private SearchService searchService;

    // ── Master search — happy paths ──────────────────────────────────────────

    @Test
    @DisplayName("GET /search/masters — finds masters by city when masters exist in city")
    void should_findMastersByCity_when_mastersExistInCity() throws Exception {
        seedMasterWithCity("Київ", "4.50");
        seedMasterWithCity("Київ", "4.20");
        seedMasterWithCity("Київ", "3.80");
        seedMasterWithCity("Харків", "4.90");

        log.debug("Act: GET {}?city=Київ — must return 3 masters", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode root = objectMapper.readTree(response.getBody());
        assertThat(root.path("data").path("data").size())
                .as("only Київ masters should be returned")
                .isEqualTo(3);
        assertThat(root.path("data").path("totalElements").asLong()).isEqualTo(3);
    }

    /**
     * POSITIVE address-projection lock for {@code SearchService#mapMasterRow}.
     *
     * <p>Every other address assertion in this class and in {@code SearchServiceTest} is a
     * NEGATIVE one (address blanked), and {@code MasterType#fromProjection} fails <b>CLOSED</b>:
     * a drifted column index, a future enum value, or a non-{@code String} JDBC object all
     * yield {@code null} → {@code disclosesOwnAddress} false → every address silently blanked,
     * with no error and a fully green suite. {@code SearchServiceTest} cannot catch that — it
     * hand-builds its {@code Object[]} rows, so it asserts the mapper against the very index
     * layout that would have drifted.
     *
     * <p>This test therefore drives the REAL native query against Testcontainers Postgres and
     * proves the trio comes back POPULATED for the one {@link com.beautica.master.entity.MasterType}
     * the locked matrix discloses. It mirrors {@code FavoriteMigrationIT}'s positive test for the
     * favourites surface, which is the same projection contract on a different query.
     *
     * <p>Calls {@code SearchService} directly rather than over HTTP on purpose: the controller
     * applies a SECOND, caller-dependent auth gate ({@code withoutStreetAddress} for anonymous
     * callers) that would blank the trio again and hide the very thing under test. The auth gate
     * has its own coverage in {@code SearchControllerTest}; what is unguarded is the row mapper.
     */
    @Test
    @DisplayName("searchMasters — an INDEPENDENT_MASTER's street/buildingNo/locationNote come back "
            + "POPULATED from the real projection (guards silent blanking on index/enum drift)")
    void should_projectOwnAddress_when_independentMasterMatchesSearch() {
        UUID masterId = seedMasterWithCity("Київ", "4.50");
        jdbcTemplate.update(
                "UPDATE users SET street = ?, building_no = ?, location_note = ? "
                        + "WHERE id = (SELECT user_id FROM masters WHERE id = ?)",
                "вул. Хрещатик", "1A", "green door", masterId);

        Page<MasterSearchResult> results = searchService.searchMasters(
                new MasterSearchRequest(new LocationFilter(majorCityIdByName("Київ"), null),
                        null, null, null, null, null, null, null, null, null, null, null),
                PageRequest.of(0, 20));

        assertThat(results.getContent())
                .as("the seeded INDEPENDENT_MASTER must be the single match")
                .hasSize(1);
        assertThat(results.getContent().get(0))
                .extracting(MasterSearchResult::street, MasterSearchResult::buildingNo,
                        MasterSearchResult::locationNote)
                .as("an INDEPENDENT_MASTER's own address is the one the locked matrix discloses — "
                        + "all three must survive the projection, not be silently nulled")
                .containsExactly("вул. Хрещатик", "1A", "green door");
    }

    @Test
    @DisplayName("GET /search/masters — filters by category when master has service in category")
    void should_filterByCategory_when_masterHasServiceInCategory() throws Exception {
        UUID m1 = seedMaster("Київ", "4.00");
        seedServiceWithCategory(m1, m1, "MANICURE", new BigDecimal("250.00"), true, true);

        UUID m2 = seedMaster("Київ", "4.00");
        seedServiceWithCategory(m2, m2, "HAIRCUT", new BigDecimal("400.00"), true, true);

        log.debug("Act: GET {}?category=MANICURE — must return 1 master", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?category=MANICURE&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size()).isEqualTo(1);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(m1.toString());
    }

    @Test
    @DisplayName("GET /search/masters — filters by price range using HAVING aggregate")
    void should_filterByPriceRange_when_minAndMaxPriceSet() throws Exception {
        seedMasterWithService("Київ", "4.00", new BigDecimal("150.00"));
        seedMasterWithService("Київ", "4.00", new BigDecimal("300.00"));
        seedMasterWithService("Київ", "4.00", new BigDecimal("600.00"));

        log.debug("Act: GET {}?minPrice=200&maxPrice=500 — only 300 in range", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?minPrice=200&maxPrice=500&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size()).isEqualTo(1);
        assertThat(data.path("totalElements").asLong())
                .as("HAVING-aware count must match the filtered page size")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/masters — filters by minimum rating")
    void should_filterByMinRating_when_ratingSet() throws Exception {
        seedMasterWithCity("Київ", "3.50");
        seedMasterWithCity("Київ", "4.00");
        seedMasterWithCity("Київ", "4.80");

        log.debug("Act: GET {}?minRating=4.0 — must return 2 masters", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?minRating=4.0&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size()).isEqualTo(2);
    }

    @Test
    @DisplayName("GET /search/masters — totalElements correct when many masters match a filter and page is small")
    void should_returnCorrectTotalElements_when_manyMastersMatchFilter() throws Exception {
        for (int i = 0; i < 7; i++) {
            seedMasterWithCity("Київ", "4.00");
        }

        log.debug("Act: GET {}?city=Київ&size=3 — must return 3 in content, totalElements=7", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=3", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size()).isEqualTo(3);
        assertThat(data.path("totalElements").asLong()).isEqualTo(7L);
        assertThat(data.path("totalPages").asInt()).isEqualTo(3);
    }

    @Test
    @DisplayName("GET /search/masters — an out-of-range page reports the TRUE total, not 0")
    void should_reportTrueTotal_when_masterPageIsPastTheEnd() throws Exception {
        for (int i = 0; i < 7; i++) {
            seedMasterWithCity("Київ", "4.00");
        }

        // Single-query pagination reads totalElements off COUNT(*) OVER() on the
        // first returned row; with zero rows there is no row to read it from, so the
        // service falls back to a first-page probe. Without that probe this reports 0
        // and the client is told "no results" for a query matching 7 providers.
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=9&size=3",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size()).isZero();
        assertThat(data.path("totalElements").asLong())
                .as("out-of-range page must still report the true match count")
                .isEqualTo(7L);
    }

    @Test
    @DisplayName("GET /search/salons — an out-of-range page reports the TRUE total, not 0")
    void should_reportTrueTotal_when_salonPageIsPastTheEnd() throws Exception {
        for (int i = 0; i < 3; i++) {
            seedBookableActiveSalon("Київ", null);
        }

        // Static (unfiltered) salon path — same single-query pagination trade as the
        // master path above, same first-page probe fallback.
        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=9&size=2",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size()).isZero();
        assertThat(data.path("totalElements").asLong())
                .as("out-of-range page must still report the true match count")
                .isEqualTo(3L);
    }

    @Test
    @DisplayName("GET /search/masters — a genuinely empty FIRST page still reports 0 (no probe)")
    void should_reportZeroTotal_when_firstPageGenuinelyMatchesNothing() throws Exception {
        seedMasterWithCity("Київ", "4.00");

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Одеса") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong()).isZero();
    }

    @Test
    @DisplayName("GET /search/masters — empty content when city has no masters")
    void should_returnEmptyList_when_noCityMatch() throws Exception {
        seedMasterWithCity("Київ", "4.00");

        log.debug("Act: GET {}?city=Одеса — must return 0 masters", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Одеса") + "&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").isArray()).isTrue();
        assertThat(data.path("data").size()).isEqualTo(0);
        assertThat(data.path("totalElements").asLong()).isEqualTo(0L);
    }

    // ── Public / no-auth coverage ────────────────────────────────────────────

    @Test
    @DisplayName("GET /search/{masters,salons} — both endpoints return 200 without auth")
    void should_return200WithNoAuth_when_searchEndpointsAccessed() {

        ResponseEntity<String> mastersResponse = restTemplate.exchange(
                MASTERS_URL + "?page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);
        ResponseEntity<String> salonsResponse = restTemplate.exchange(
                SALONS_URL + "?page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(mastersResponse.getStatusCode())
                .as("masters search must be reachable without bearer token")
                .isEqualTo(HttpStatus.OK);
        assertThat(salonsResponse.getStatusCode())
                .as("salons search must be reachable without bearer token")
                .isEqualTo(HttpStatus.OK);
    }

    // ── Carryover from Phase 6.3 (deferred IT coverage) ──────────────────────

    @Test
    @DisplayName("GET /search/masters — excludes masters with masters.is_active=false")
    void should_excludeInactiveMasters_when_searchPerformed() throws Exception {
        UUID activeId = seedMasterWithCity("Київ", "4.00");
        UUID inactiveId = seedMasterWithCity("Київ", "4.00");
        jdbcTemplate.update("UPDATE masters SET is_active = false WHERE id = ?", inactiveId);

        log.debug("Act: GET {}?city=Київ — inactive master must NOT appear", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode rows = objectMapper.readTree(response.getBody()).path("data").path("data");
        assertThat(rows.size()).isEqualTo(1);
        assertThat(rows.get(0).path("masterId").asText()).isEqualTo(activeId.toString());
    }

    @Test
    @DisplayName("GET /search/masters — excludes masters whose user has users.is_active=false")
    void should_excludeInactiveUsers_when_searchPerformed() throws Exception {
        UUID active = seedMasterWithCity("Київ", "4.00");
        UUID inactive = seedMasterWithCity("Київ", "4.00");
        UUID inactiveUserId = jdbcTemplate.queryForObject(
                "SELECT user_id FROM masters WHERE id = ?", UUID.class, inactive);
        jdbcTemplate.update("UPDATE users SET is_active = false WHERE id = ?", inactiveUserId);

        log.debug("Act: GET {}?city=Київ — master with inactive user must NOT appear", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode rows = objectMapper.readTree(response.getBody()).path("data").path("data");
        assertThat(rows.size()).isEqualTo(1);
        assertThat(rows.get(0).path("masterId").asText()).isEqualTo(active.toString());
    }

    @Test
    @DisplayName("GET /search/masters — price aggregate ignores master_services rows where is_active=false")
    void should_excludeInactiveMasterServices_when_priceFiltered() throws Exception {
        UUID master = seedMaster("Київ", "4.00");

        // Active row: price 600 (above filter ceiling)
        seedServiceWithCategory(master, master, "MANICURE", new BigDecimal("600.00"), true, true);
        // Inactive row: price 250 (would be in range if it counted)
        seedServiceWithCategory(master, master, "MANICURE", new BigDecimal("250.00"), true, false);

        log.debug("Act: GET {}?minPrice=200&maxPrice=300 — inactive master_services must NOT contribute to MIN aggregate", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?minPrice=200&maxPrice=300&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size())
                .as("master with only an inactive 250.00 service must not appear in [200,300] price filter")
                .isEqualTo(0);
        assertThat(data.path("totalElements").asLong()).isEqualTo(0L);
    }

    @Test
    @DisplayName("GET /search/masters — totalElements matches HAVING-filtered count, not pre-HAVING DISTINCT")
    void should_returnCorrectTotalElements_with_priceHavingFilter() throws Exception {
        // 1 master in [200,500], 2 outside — naive COUNT(DISTINCT m.id) without HAVING would
        // return 3 and produce phantom pages. Real count must be 1.
        seedMasterWithService("Київ", "4.00", new BigDecimal("100.00"));
        seedMasterWithService("Київ", "4.00", new BigDecimal("350.00"));
        seedMasterWithService("Київ", "4.00", new BigDecimal("700.00"));

        log.debug("Act: GET {}?minPrice=200&maxPrice=500 — totalElements must be 1, not 3", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?minPrice=200&maxPrice=500&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size()).isEqualTo(1);
        assertThat(data.path("totalElements").asLong())
                .as("HAVING-aware count must reflect actual filtered rows")
                .isEqualTo(1L);
    }

    // ── Price band-overlap fix — MULTI-service masters (regression net) ───────
    // The earlier predicate filtered on the whole-catalogue floor column
    // (m.min_effective_price): min bound tested floor >= :minPrice (should be
    // CEILING >= :minPrice) and the band was never scoped to the active filter.
    // Every case below seeds a master with TWO services so floor != ceiling —
    // exactly what the old single-service tests (floor == ceiling) could not catch.
    // Band semantics mirror the salon path: ceiling >= :minPrice AND floor <= :maxPrice.

    @Test
    @DisplayName("GET /search/masters — maxPrice excludes an expensive-only master and keeps a master whose floor clears the ceiling")
    void should_excludeExpensiveOnlyMaster_when_maxPriceBelowEntireBand() throws Exception {
        // A band [100,800] — its cheapest 100 sits under the ceiling.
        UUID a = seedMasterWithTwoServices("Київ", "4.00", "MANICURE",
                new BigDecimal("100.00"), new BigDecimal("800.00"));
        // B band [1000,1200] — every service above the ceiling.
        seedMasterWithTwoServices("Київ", "4.00", "MANICURE",
                new BigDecimal("1000.00"), new BigDecimal("1200.00"));

        log.debug("Act: GET {}?maxPrice=300 — A(floor 100) in, B(floor 1000) out", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?maxPrice=300&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size())
                .as("only A (floor 100 <= 300) survives; B (floor 1000 > 300) is excluded")
                .isEqualTo(1);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(a.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/masters — minPrice above a master's ENTIRE band (ceiling 800 < 900) excludes it (min-bound correctness lock; ceiling-vs-floor discrimination lives in the min-only band test)")
    void should_excludeMaster_when_minPriceAboveEntireBand() throws Exception {
        // A band [100,800] — ceiling 800 < 900 → A must NOT match even though its
        // cheap 100 would pass a (wrong) floor-driven predicate inversion.
        UUID a = seedMasterWithTwoServices("Київ", "4.00", "MANICURE",
                new BigDecimal("100.00"), new BigDecimal("800.00"));
        // B band [1000,1200] — ceiling 1200 >= 900 → B matches.
        UUID b = seedMasterWithTwoServices("Київ", "4.00", "MANICURE",
                new BigDecimal("1000.00"), new BigDecimal("1200.00"));

        log.debug("Act: GET {}?minPrice=900 — B(ceiling 1200) in, A(ceiling 800) out", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?minPrice=900&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size())
                .as("only B (ceiling 1200 >= 900) survives; A (ceiling 800 < 900) is excluded")
                .isEqualTo(1);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(b.toString());
        for (JsonNode row : data.path("data")) {
            assertThat(row.path("masterId").asText())
                    .as("A's cheap 100 must NOT drive inclusion under minPrice=900")
                    .isNotEqualTo(a.toString());
        }
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/masters — both bounds: a master is included when its band overlaps [min,max], not when a single service falls inside")
    void should_includeMaster_when_bandOverlapsBothBounds() throws Exception {
        // A band [100,800] overlaps [400,500] (ceiling 800 >= 400 AND floor 100 <= 500)
        // even though NEITHER seeded service price (100, 800) lands inside [400,500].
        UUID a = seedMasterWithTwoServices("Київ", "4.00", "MANICURE",
                new BigDecimal("100.00"), new BigDecimal("800.00"));

        log.debug("Act: GET {}?minPrice=400&maxPrice=500 — band [100,800] overlaps the window", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?minPrice=400&maxPrice=500&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size())
                .as("band-overlap inclusion: [100,800] overlaps [400,500] despite no service price in range")
                .isEqualTo(1);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(a.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/masters — min-only band test: master included iff its ceiling clears minPrice")
    void should_applyMinOnlyBand_usingCeiling() throws Exception {
        // [100,800] — ceiling 800 >= 500 → included.
        UUID included = seedMasterWithTwoServices("Київ", "4.00", "MANICURE",
                new BigDecimal("100.00"), new BigDecimal("800.00"));
        // [100,200] — ceiling 200 < 500 → excluded.
        seedMasterWithTwoServices("Київ", "4.00", "MANICURE",
                new BigDecimal("100.00"), new BigDecimal("200.00"));

        log.debug("Act: GET {}?minPrice=500 — [100,800] in, [100,200] out", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?minPrice=500&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size())
                .as("min-only: ceiling 800 clears 500; ceiling 200 does not")
                .isEqualTo(1);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(included.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/masters — max-only band test: master included iff its floor is at or below maxPrice")
    void should_applyMaxOnlyBand_usingFloor() throws Exception {
        // [1000,1200] — floor 1000 > 500 → excluded.
        seedMasterWithTwoServices("Київ", "4.00", "MANICURE",
                new BigDecimal("1000.00"), new BigDecimal("1200.00"));
        // [100,800] — floor 100 <= 500 → included.
        UUID included = seedMasterWithTwoServices("Київ", "4.00", "MANICURE",
                new BigDecimal("100.00"), new BigDecimal("800.00"));

        log.debug("Act: GET {}?maxPrice=500 — [100,800] in, [1000,1200] out", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?maxPrice=500&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size())
                .as("max-only: floor 100 is within 500; floor 1000 is not")
                .isEqualTo(1);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(included.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/masters — price band is SCOPED to the category filter (a cheap service in another category must not rescue a master)")
    void should_scopePriceBandToCategory_when_categoryAndMaxSet() throws Exception {
        // Trap: cheap HAIRCUT 100 + expensive MANICURE 900. The whole-catalogue
        // cheapest is 100, but the MANICURE-scoped band is [900,900]. Under the old
        // unscoped predicate (floor 100 <= 300) this master wrongly survived.
        UUID trap = seedMaster("Київ", "4.00");
        seedServiceWithCategory(trap, trap, "HAIRCUT", new BigDecimal("100.00"), true, true);
        seedServiceWithCategory(trap, trap, "MANICURE", new BigDecimal("900.00"), true, true);
        // Control: a genuine MANICURE 200 inside the window.
        UUID control = seedMaster("Київ", "4.00");
        seedServiceWithCategory(control, control, "MANICURE", new BigDecimal("200.00"), true, true);

        log.debug("Act: GET {}?category=MANICURE&maxPrice=300 — scoped band [900,900] excludes the trap", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?category=MANICURE&maxPrice=300&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size())
                .as("MANICURE-scoped band [900,900] > 300 excludes the trap; only the control survives")
                .isEqualTo(1);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(control.toString());
        for (JsonNode row : data.path("data")) {
            assertThat(row.path("masterId").asText())
                    .as("the trap's cheap HAIRCUT 100 must not rescue it under a MANICURE filter")
                    .isNotEqualTo(trap.toString());
        }
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    // ── Phase 6.5 — dynamic SQL branches ─────────────────────────────────────

    @Test
    @DisplayName("GET /search/masters — no category/price filter returns null minEffectivePrice (JOIN elided)")
    void should_returnNullMinEffectivePrice_when_noServiceJoinNeeded() throws Exception {
        UUID masterId = seedMasterWithService("Київ", "4.50", new BigDecimal("250.00"));

        log.debug("Act: GET {}?city=Київ — no category/price filter, JOIN should be elided", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode rows = objectMapper.readTree(response.getBody()).path("data").path("data");
        assertThat(rows.size()).isEqualTo(1);
        assertThat(rows.get(0).path("masterId").asText()).isEqualTo(masterId.toString());
        // PERF-M2: min_effective_price is a pre-computed column always projected from masters.
        // The seeder's UPDATE refreshes it to 250.00, so the value is non-null even when the
        // service-join is elided (no category/price filter). The old "JOIN elided → NULL"
        // behaviour no longer applies since the column is always SELECTed from the masters row.
        assertThat(new BigDecimal(rows.get(0).path("minEffectivePrice").asText()))
                .as("min_effective_price is pre-computed and always projected — seedServiceWithCategory sets 250.00")
                .isEqualByComparingTo(new BigDecimal("250.00"));
    }

    @Test
    @DisplayName("GET /search/masters — category filter forces JOIN and returns aggregated minEffectivePrice")
    void should_returnAggregatedMinEffectivePrice_when_categoryFilterSet() throws Exception {
        UUID master = seedMaster("Київ", "4.20");
        seedServiceWithCategory(master, master, "MANICURE", new BigDecimal("180.00"), true, true);
        seedServiceWithCategory(master, master, "MANICURE", new BigDecimal("320.00"), true, true);

        log.debug("Act: GET {}?category=MANICURE — JOIN must be active, MIN must return 180.00", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?category=MANICURE&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode rows = objectMapper.readTree(response.getBody()).path("data").path("data");
        assertThat(rows.size()).isEqualTo(1);
        assertThat(new BigDecimal(rows.get(0).path("minEffectivePrice").asText()))
                .as("MIN(COALESCE(price_override, base_price)) over the two active services")
                .isEqualByComparingTo(new BigDecimal("180.00"));
    }

    @Test
    @DisplayName("GET /search/masters — flat count branch returns totalElements without HAVING when no price filter")
    void should_useFlatCountBranch_when_noPriceFilterApplied() throws Exception {
        for (int i = 0; i < 5; i++) {
            seedMasterWithCity("Київ", "4.00");
        }

        log.debug("Act: GET {}?city=Київ&size=2 — flat count branch — totalElements must equal 5", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=2", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size()).isEqualTo(2);
        assertThat(data.path("totalElements").asLong())
                .as("flat COUNT(DISTINCT m.id) must count every active master in Київ")
                .isEqualTo(5L);
    }

    @Test
    @DisplayName("GET /search/masters — wrapped-subquery count branch honours HAVING price filter")
    void should_useSubqueryCountBranch_when_priceFilterApplied() throws Exception {
        // Five candidates; price filter should retain exactly two.
        seedMasterWithService("Київ", "4.00", new BigDecimal("100.00"));   // below
        seedMasterWithService("Київ", "4.00", new BigDecimal("250.00"));   // in range
        seedMasterWithService("Київ", "4.00", new BigDecimal("400.00"));   // in range
        seedMasterWithService("Київ", "4.00", new BigDecimal("700.00"));   // above
        seedMasterWithService("Київ", "4.00", new BigDecimal("900.00"));   // above

        log.debug("Act: GET {}?minPrice=200&maxPrice=500 — subquery count branch — totalElements must equal 2", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?minPrice=200&maxPrice=500&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size()).isEqualTo(2);
        assertThat(data.path("totalElements").asLong())
                .as("subquery wrapper must respect HAVING — exactly 2 masters fall inside [200,500]")
                .isEqualTo(2L);
    }

    // ── Phase 6.5 — caching ──────────────────────────────────────────────────

    @Test
    @DisplayName("GET /search/masters — first 5 pages populate the search:masters:browse cache")
    void should_populateCache_when_firstPagesQueried() {
        Cache cache = cacheManager.getCache("search:masters:browse");
        assertThat(cache).as("search:masters:browse cache must be registered").isNotNull();
        cache.clear();

        seedMasterWithCity("Київ", "4.00");

        log.debug("Act: GET {}?city=Київ — expect cache to be populated after the call", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        long cachedEntries = countNativeEntries(cache);
        assertThat(cachedEntries)
                .as("first call must populate exactly one entry in search:masters:browse")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/masters — page index >= 5 skips the cache (cold-path)")
    void should_skipCache_when_pageIndexIsAtOrAboveFive() {
        seedMasterWithCity("Київ", "4.00");

        Cache cache = cacheManager.getCache("search:masters:browse");
        assertThat(cache).isNotNull();
        cache.clear();
        long before = countNativeEntries(cache);

        // Page 5 (0-indexed) — the @Cacheable condition is `pageNumber < 5`, so
        // this call must bypass the cache. With size=1 and 1 seeded master, the
        // service returns an empty content list but the underlying query still
        // runs.
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=5&size=1", HttpMethod.GET,
                anonymous(), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        long after = countNativeEntries(cache);
        assertThat(after)
                .as("page=5 is above the cache window; no entry must be written")
                .isEqualTo(before);
    }

    /**
     * Caffeine cache size probe — {@link Cache#getNativeCache()} surfaces the
     * underlying Caffeine cache, which exposes an estimated entry count. The
     * estimate is exact in single-threaded test code immediately after a
     * synchronous call.
     */
    private long countNativeEntries(Cache cache) {
        Object native_ = cache.getNativeCache();
        if (native_ instanceof com.github.benmanes.caffeine.cache.Cache<?, ?> caffeine) {
            return caffeine.estimatedSize();
        }
        throw new IllegalStateException("Expected Caffeine cache, got " + native_.getClass());
    }

    // ── Phase 6.5 QA — combined filters, salons, missing services, cache keys ─

    @Test
    @DisplayName("GET /search/masters — combines all filters and returns only the matching master")
    void should_combineAllFiltersAndReturnOnlyMatchingMaster_when_fullFilterRequest() throws Exception {
        // m1: matches every predicate
        UUID m1 = seedMasterWithServiceCategoryAndPrice("Київ", "4.50", "MANICURE", new BigDecimal("180.00"));
        // m2: out of price range — fails minPrice
        seedMasterWithServiceCategoryAndPrice("Київ", "4.50", "MANICURE", new BigDecimal("50.00"));
        // m3: wrong category
        seedMasterWithServiceCategoryAndPrice("Київ", "4.50", "HAIRCUT", new BigDecimal("200.00"));
        // m4: rating below threshold
        seedMasterWithServiceCategoryAndPrice("Київ", "3.00", "MANICURE", new BigDecimal("180.00"));

        log.debug("Act: GET {} with full filter set — must return only m1", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&category=MANICURE&minPrice=100.00&maxPrice=300.00&minRating=4.0"
                        + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode page = objectMapper.readTree(response.getBody()).path("data");
        assertThat(page.path("totalElements").asLong())
                .as("only the fully-conforming master must be counted")
                .isEqualTo(1L);
        assertThat(page.path("data").size()).isEqualTo(1);
        assertThat(page.path("data").get(0).path("masterId").asText()).isEqualTo(m1.toString());
    }

    @Test
    @DisplayName("GET /search/masters — second identical call hits cache without growing entry count")
    void should_returnCachedResultWithoutHittingDb_when_secondIdenticalCall() throws Exception {
        Cache cache = cacheManager.getCache("search:masters:browse");
        assertThat(cache).as("search:masters:browse cache must be registered").isNotNull();
        cache.clear();

        seedMasterWithCity("Київ", "4.00");

        String url = MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20";

        // First call: cache miss → populates entry
        ResponseEntity<String> first = restTemplate.exchange(url, HttpMethod.GET, anonymous(), String.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(countNativeEntries(cache))
                .as("first call must populate exactly one cache entry")
                .isEqualTo(1L);

        // Second identical call: cache hit → no new entry, identical body
        ResponseEntity<String> second = restTemplate.exchange(url, HttpMethod.GET, anonymous(), String.class);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(countNativeEntries(cache))
                .as("second identical call must reuse the same cache entry")
                .isEqualTo(1L);

        // Bodies must be byte-identical when cache is hit
        assertThat(objectMapper.readTree(second.getBody()))
                .as("cached body must match the original")
                .isEqualTo(objectMapper.readTree(first.getBody()));
    }

    @Test
    @DisplayName("GET /search/masters — distinct cache keys produced when requests differ by a single filter")
    void should_useDistinctCacheKeys_when_requestsDifferByOnlyOneFilter() {
        Cache cache = cacheManager.getCache("search:masters:browse");
        assertThat(cache).as("search:masters:browse cache must be registered").isNotNull();
        cache.clear();

        seedMasterWithCity("Київ", "4.00");
        seedMasterWithCity("Львів", "4.00");

        restTemplate.exchange(MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);
        restTemplate.exchange(MASTERS_URL + "?location.cityId=" + majorCityIdByName("Львів") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(countNativeEntries(cache))
                .as("each distinct filter combo must occupy its own cache entry")
                .isEqualTo(2L);
    }

    @Test
    @DisplayName("GET /search/masters — a scheduled master with NO master_services rows is not discoverable "
            + "(bookability: >=1 active service AND hours, 2026-10-05); a sibling with one service is")
    void should_excludeMaster_when_masterHasNoMasterServicesRows() throws Exception {
        UUID withoutServices = seedMasterWithoutServices("Київ", "4.00");
        UUID withService = seedMasterWithCity("Київ", "4.00");

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode page = objectMapper.readTree(response.getBody()).path("data");
        assertThat(masterIds(page))
                .as("the service-less master has hours (seedMaster), so only the missing service excludes it")
                .containsExactly(withService.toString())
                .doesNotContain(withoutServices.toString());
        assertThat(page.path("totalElements").asLong()).isEqualTo(1L);
        assertThat(page.path("data").get(0).path("minEffectivePrice").isNull())
                .as("a JDBC-seeded service leaves min_effective_price NULL → projected as JSON null")
                .isTrue();
    }

    @Test
    @DisplayName("GET /search/masters — master without services excluded when category filter forces the JOIN")
    void should_excludeMasterWithoutServices_when_categoryFilterApplied() throws Exception {
        seedMasterWithoutServices("Київ", "4.00");

        log.debug("Act: GET {}?city=Київ&category=MANICURE — JOIN active, master without services must drop", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&category=MANICURE&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode page = objectMapper.readTree(response.getBody()).path("data");
        assertThat(page.path("totalElements").asLong())
                .as("category filter forces JOIN to master_services — master without rows must not appear")
                .isZero();
        assertThat(page.path("data").size()).isZero();
    }

    // ── Phase 6.5 QA — salon search IT parity ────────────────────────────────

    @Test
    @DisplayName("GET /search/salons — finds salons by city when salons exist in city")
    void should_findSalonsByCity_when_salonsExistInCity() throws Exception {
        seedBookableActiveSalon("Київ", "Region-A");
        seedBookableActiveSalon("Львів", "Region-B");

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode page = objectMapper.readTree(response.getBody()).path("data");
        assertThat(page.path("totalElements").asLong()).isEqualTo(1L);
        assertThat(page.path("data").get(0).path("cityLabel").asText()).isEqualTo("Київ");
    }

    @Test
    @DisplayName("GET /search/salons — empty page when no salons match city")
    void should_returnEmptyList_when_noSalonsMatchCity() throws Exception {
        seedBookableActiveSalon("Київ", null);

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + majorCityIdByName("Одеса") + "&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(objectMapper.readTree(response.getBody())
                .path("data").path("totalElements").asLong()).isZero();
    }

    @Test
    @DisplayName("GET /search/salons — first 5 pages populate the search:salons:browse cache")
    void should_populateSalonCache_when_firstPagesQueried() {
        Cache cache = cacheManager.getCache("search:salons:browse");
        assertThat(cache).as("search:salons:browse cache must be registered").isNotNull();
        cache.clear();

        seedBookableActiveSalon("Київ", null);

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(countNativeEntries(cache))
                .as("first salon search call must populate exactly one entry")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/salons — page index >= 5 skips the search:salons:browse cache")
    void should_skipSalonCache_when_pageIndexIsAtOrAboveFive() {
        Cache cache = cacheManager.getCache("search:salons:browse");
        assertThat(cache).as("search:salons:browse cache must be registered").isNotNull();
        cache.clear();

        seedBookableActiveSalon("Київ", null);

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=5&size=1", HttpMethod.GET,
                anonymous(), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(countNativeEntries(cache))
                .as("page=5 is above the cache window — no entry must be written")
                .isZero();
    }

    // ── Phase 10.5 — SALON_ADMIN exclusion (Q6 verify-not-present + Q9 cross-role) ─

    @Test
    @DisplayName("GET /search/masters — a SALON_ADMIN account never appears in master results AND is not counted (no pagination leak)")
    void should_excludeSalonAdmin_fromBothResultsAndTotalElements() throws Exception {
        UUID legitMaster = seedMasterWithCity("Київ", "4.40");
        UUID adminMasterId = seedSalonAdminMaster("Київ", "4.95");

        log.debug("Act: GET {}?location.cityId=Київ — SALON_ADMIN must be absent from data AND from totalElements", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size())
                .as("only the non-admin master is discoverable")
                .isEqualTo(1);
        assertThat(data.path("data").get(0).path("masterId").asText())
                .isEqualTo(legitMaster.toString());
        // Q6: assert the admin id is NOT present, not merely that size==1.
        for (JsonNode row : data.path("data")) {
            assertThat(row.path("masterId").asText())
                    .as("the SALON_ADMIN master row must never surface")
                    .isNotEqualTo(adminMasterId.toString());
        }
        // Q9: the predicate must live in the COUNT path too — a leaked admin in
        // totalElements would let an anonymous caller infer admin existence via
        // phantom pages even when the row itself is filtered from the content.
        assertThat(data.path("totalElements").asLong())
                .as("count path excludes SALON_ADMIN — no pagination existence-oracle")
                .isEqualTo(1L);
    }

    // ── Phase 10.5 — district-primary FK filter (read side, end-to-end) ──────

    @Test
    @DisplayName("GET /search/masters — district-primary: ?location.districtId returns only masters in that district, not the rest of the city")
    void should_filterMastersByDistrict_when_districtIdSupplied() throws Exception {
        UUID districtA = districtIdInCity("Київ", 0);
        UUID districtB = districtIdInCity("Київ", 1);
        UUID inDistrictA = seedIndependentMasterInDistrict("Київ", districtA, "4.30");
        seedIndependentMasterInDistrict("Київ", districtB, "4.70");

        log.debug("Act: GET {}?location.cityId=Київ&location.districtId=A — district wins, only district-A master", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ")
                        + "&location.districtId=" + districtA + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("data").size())
                .as("district-primary: a supplied districtId wins over the city")
                .isEqualTo(1);
        assertThat(data.path("data").get(0).path("masterId").asText())
                .isEqualTo(inDistrictA.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/masters — districted city WITHOUT a districtId widens to city-level (both district masters returned)")
    void should_widenToCityLevel_when_districtedCityHasNoDistrictId() throws Exception {
        UUID districtA = districtIdInCity("Київ", 0);
        UUID districtB = districtIdInCity("Київ", 1);
        seedIndependentMasterInDistrict("Київ", districtA, "4.30");
        seedIndependentMasterInDistrict("Київ", districtB, "4.70");

        log.debug("Act: GET {}?location.cityId=Київ (no districtId) — read side widens to whole city", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("a districted city without a district widens to city-level on the read side (write-side is Phase 10.6)")
                .isEqualTo(2L);
    }

    @Test
    @DisplayName("GET /search/salons — district-primary: ?location.districtId filters salons by district, not the whole city")
    void should_filterSalonsByDistrict_when_districtIdSupplied() throws Exception {
        UUID districtA = districtIdInCity("Київ", 0);
        UUID districtB = districtIdInCity("Київ", 1);
        seedSalonInDistrict("Київ", districtA, "Salon District A");
        seedSalonInDistrict("Київ", districtB, "Salon District B");

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + majorCityIdByName("Київ")
                        + "&location.districtId=" + districtA + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode page = objectMapper.readTree(response.getBody()).path("data");
        assertThat(page.path("totalElements").asLong())
                .as("salon search honours the district-primary FK filter")
                .isEqualTo(1L);
        assertThat(page.path("data").get(0).path("name").asText()).isEqualTo("Salon District A");
        assertThat(page.path("data").get(0).path("districtLabel").asText())
                .as("resolved districtLabel is the taxonomy name_uk — no extra round-trip")
                .isNotBlank();
    }

    // ── Phase 10.5 — SALON_MASTER salon-link locality (multi-salon 2.11–2.14) ─

    @Test
    @DisplayName("GET /search/masters — Phase 19.7: an employed SALON_MASTER is NEVER returned (reachable only via the salon page); an INDEPENDENT_MASTER in the same district IS returned")
    void should_excludeSalonMasterButReturnIndependent_when_searchedByDistrict() throws Exception {
        UUID district = districtIdInCity("Київ", 0);

        // An employed SALON_MASTER whose salon sits in the searched district.
        // Pre-19.7 the salon-link COALESCE locality made this master discoverable
        // here; Phase 19.7 (decision 7) restricts /search/masters to
        // INDEPENDENT_MASTER only, so this row must be absent from data AND count.
        UUID salonMasterId = seedSalonMasterWithSalonDistrictAndUserDistrict(
                "Київ", district, district, "4.95");
        // An independent master in the same district — still discoverable.
        // Give the SALON_MASTER a salon service too, so its exclusion below is the role rule under
        // test, not a missing service (bookability, 2026-10-05).
        BookableMasterSeeder.assignNewSalonService(jdbcTemplate, jdbcTemplate.queryForObject(
                "SELECT salon_id FROM masters WHERE id = ?", UUID.class, salonMasterId), salonMasterId);
        UUID independentId = seedIndependentMasterInDistrict("Київ", district, "4.10");

        log.debug("Act: GET {} by district — SALON_MASTER must be excluded (salon-page only), INDEPENDENT_MASTER returned", MASTERS_URL);
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ")
                        + "&location.districtId=" + district + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("Phase 19.7: only the INDEPENDENT_MASTER is counted — SALON_MASTER excluded from the count path (no pagination existence-oracle)")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText())
                .as("the single returned row is the independent master")
                .isEqualTo(independentId.toString());
        // Explicit Q6 verify-not-present: the SALON_MASTER id must never surface.
        for (JsonNode row : data.path("data")) {
            assertThat(row.path("masterId").asText())
                    .as("the employed SALON_MASTER must never appear in /search/masters")
                    .isNotEqualTo(salonMasterId.toString());
        }
    }

    @Test
    @DisplayName("GET /search/masters — an INDEPENDENT_MASTER (no salon) is discovered via its own user-row district (COALESCE falls through)")
    void should_resolveIndependentMasterLocalityViaUserRow_when_searchedByDistrict() throws Exception {
        UUID district = districtIdInCity("Київ", 0);
        UUID masterId = seedIndependentMasterInDistrict("Київ", district, "4.10");

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ")
                        + "&location.districtId=" + district + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("no salon link → COALESCE falls through to the user row's district")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(masterId.toString());
    }

    // ── Phase 10.5 — resolved labels (no round-trip; null districtLabel for non-districted) ─

    @Test
    @DisplayName("GET /search/masters — district master carries resolved cityLabel AND districtLabel name_uk in one response")
    void should_stampBothLabels_when_masterIsInADistrict() throws Exception {
        UUID district = districtIdInCity("Київ", 0);
        seedIndependentMasterInDistrict("Київ", district, "4.80");

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ")
                        + "&location.districtId=" + district + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode row = objectMapper.readTree(response.getBody()).path("data").path("data").get(0);
        assertThat(row.path("cityLabel").asText())
                .as("cityLabel resolved from taxonomy name_uk with no extra client round-trip")
                .isEqualTo("Київ");
        assertThat(row.path("districtLabel").isNull())
                .as("districted master → districtLabel is the taxonomy name_uk, not null")
                .isFalse();
        assertThat(row.path("districtLabel").asText()).isNotBlank();
        // §I — internal FK UUIDs are not exposed on this permitAll endpoint.
        assertThat(row.path("cityId").isMissingNode())
                .as("internal city UUID must not leak on the public search DTO")
                .isTrue();
        assertThat(row.path("districtId").isMissingNode()).isTrue();
    }

    @Test
    @DisplayName("GET /search/salons — non-districted salon has resolved cityLabel and a null districtLabel")
    void should_returnNullDistrictLabel_when_salonCityIsNotDistricted() throws Exception {
        seedBookableActiveSalon("Львів", null);

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + majorCityIdByName("Львів") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode row = objectMapper.readTree(response.getBody()).path("data").path("data").get(0);
        assertThat(row.path("cityLabel").asText()).isEqualTo("Львів");
        assertThat(row.path("districtLabel").isNull())
                .as("salon with no district FK → districtLabel surfaces as JSON null")
                .isTrue();
    }

    // ── Phase 19.7 — master role scope (decision 7) ──────────────────────────

    @Test
    @DisplayName("GET /search/masters — Phase 19.7: SALON_MASTER absent, INDEPENDENT_MASTER present with its minEffectivePrice")
    void should_returnOnlyIndependentMaster_when_salonMasterAlsoInCity() throws Exception {
        // One employed SALON_MASTER and one INDEPENDENT_MASTER in the same city.
        UUID salonMasterId = seedEmployedSalonMaster("Київ", "4.90");
        UUID independentId = seedMaster("Київ", "4.10");
        seedServiceWithCategory(independentId, independentId, "MANICURE",
                new BigDecimal("250.00"), true, true);

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("only the INDEPENDENT_MASTER is discoverable; the SALON_MASTER is reachable only via the salon page")
                .isEqualTo(1L);
        JsonNode row = data.path("data").get(0);
        assertThat(row.path("masterId").asText())
                .as("the single returned master is the independent one")
                .isEqualTo(independentId.toString());
        assertThat(new BigDecimal(row.path("minEffectivePrice").asText()))
                .as("the independent master surfaces with its pre-computed minEffectivePrice")
                .isEqualByComparingTo(new BigDecimal("250.00"));
        for (JsonNode r : data.path("data")) {
            assertThat(r.path("masterId").asText())
                    .as("the SALON_MASTER id must never surface in /search/masters")
                    .isNotEqualTo(salonMasterId.toString());
        }
    }

    @Test
    @DisplayName("GET /search/masters — Phase 361: bookable SALON_OWNER master absent, INDEPENDENT_MASTER present (predicate u.role = INDEPENDENT_MASTER)")
    void should_excludeSalonOwnerMaster_when_ownerHasBookableMasterRow() throws Exception {
        UUID salonId = BookableMasterSeeder.insertSalon(jdbcTemplate, "OwnerMasterSalon-" + UUID.randomUUID());
        UUID ownerUserId = jdbcTemplate.queryForObject(
                "SELECT owner_id FROM salons WHERE id = ?", UUID.class, salonId);
        UUID ownerMasterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'SALON_OWNER', true, NOW(), NOW())",
                ownerMasterId, ownerUserId, salonId);
        BookableMasterSeeder.makeBookable(jdbcTemplate, salonId, ownerMasterId);
        UUID independentId = seedMasterWithCity("Вінниця", "4.10");

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Вінниця") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("only the INDEPENDENT_MASTER is discoverable; body=%s", response.getBody())
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText())
                .as("the single returned master is the independent one, never the owner-master")
                .isEqualTo(independentId.toString())
                .isNotEqualTo(ownerMasterId.toString());
    }

    // ── Phase 19.7 — salon price range (decision 5) ───────────────────────────

    @Test
    @DisplayName("GET /search/salons — priceMin = lowest base_price, priceMax = highest (price_max for RANGE, base_price for FIXED) across the salon's masters' active services")
    void should_returnSalonPriceRange_acrossFixedAndRangeServices() throws Exception {
        UUID salonId = seedActiveSalon("Київ", null);
        UUID masterId = seedSalonMasterFor(salonId, "Київ", "4.00");
        // FIXED 200 (floor & ceiling 200); RANGE 150..600 (floor 150, ceiling 600).
        seedSalonServiceForMaster(masterId, salonId, "MANICURE", "FIXED",
                new BigDecimal("200.00"), null, true, true);
        seedSalonServiceForMaster(masterId, salonId, "HAIRCUT", "RANGE",
                new BigDecimal("150.00"), new BigDecimal("600.00"), true, true);

        JsonNode row = singleSalonRow("Київ", null);
        assertThat(new BigDecimal(row.path("priceMin").asText()))
                .as("priceMin = MIN(base_price) across active services = 150.00")
                .isEqualByComparingTo(new BigDecimal("150.00"));
        assertThat(new BigDecimal(row.path("priceMax").asText()))
                .as("priceMax = MAX(price_max for RANGE, base_price for FIXED) = 600.00")
                .isEqualByComparingTo(new BigDecimal("600.00"));
    }

    @Test
    @DisplayName("GET /search/salons — category filter scopes the price range to matching services only")
    void should_scopeSalonPriceRange_toCategoryFilter() throws Exception {
        UUID salonId = seedActiveSalon("Київ", null);
        UUID masterId = seedSalonMasterFor(salonId, "Київ", "4.00");
        seedSalonServiceForMaster(masterId, salonId, "MANICURE", "FIXED",
                new BigDecimal("200.00"), null, true, true);
        seedSalonServiceForMaster(masterId, salonId, "HAIRCUT", "RANGE",
                new BigDecimal("150.00"), new BigDecimal("600.00"), true, true);

        // Scope to MANICURE only — the HAIRCUT 150..600 service must not count.
        JsonNode row = singleSalonRow("Київ", "MANICURE");
        assertThat(new BigDecimal(row.path("priceMin").asText()))
                .as("category-scoped priceMin = the MANICURE FIXED floor 200.00")
                .isEqualByComparingTo(new BigDecimal("200.00"));
        assertThat(new BigDecimal(row.path("priceMax").asText()))
                .as("category-scoped priceMax = the MANICURE FIXED ceiling 200.00")
                .isEqualByComparingTo(new BigDecimal("200.00"));
    }

    @Test
    @DisplayName("GET /search/salons — a salon whose only service (definition AND assignment) is INACTIVE "
            + "is not a search result (bookability, 2026-10-05)")
    void should_excludeSalon_when_salonHasNoActiveServices() throws Exception {
        UUID salonId = seedActiveSalon("Київ", null);
        UUID masterId = seedSalonMasterFor(salonId, "Київ", "4.00");
        // The master has hours (seedSalonMasterFor); only the inactive service keeps it unbookable.
        seedSalonServiceForMaster(masterId, salonId, "MANICURE", "FIXED",
                new BigDecimal("300.00"), null, false, false);

        JsonNode data = salonSearch("?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20");

        assertThat(salonIds(data)).doesNotContain(salonId.toString());
        assertThat(data.path("totalElements").asLong()).isZero();
    }

    @Test
    @DisplayName("GET /search/salons — priceMin == priceMax (equal values, not collapsed) when a single FIXED service prices the salon")
    void should_returnEqualPriceMinMax_when_singleFixedService() throws Exception {
        UUID salonId = seedActiveSalon("Київ", null);
        UUID masterId = seedSalonMasterFor(salonId, "Київ", "4.00");
        seedSalonServiceForMaster(masterId, salonId, "MANICURE", "FIXED",
                new BigDecimal("350.00"), null, true, true);

        JsonNode row = singleSalonRow("Київ", null);
        // The backend returns both values; it does NOT collapse equal endpoints
        // (that is a mobile-rendering concern). Assert both equal 350.00.
        assertThat(new BigDecimal(row.path("priceMin").asText()))
                .isEqualByComparingTo(new BigDecimal("350.00"));
        assertThat(new BigDecimal(row.path("priceMax").asText()))
                .as("priceMax equals priceMin for a lone FIXED service — both present, not collapsed")
                .isEqualByComparingTo(new BigDecimal("350.00"));
    }

    // ── Phase 19.7 — salon serviceNames (never null, DISTINCT, capped at 3) ───

    @Test
    @DisplayName("GET /search/salons — serviceNames carries the salon's distinct active service names, capped at 3")
    void should_populateSalonServiceNames_distinctAndCapped() throws Exception {
        UUID salonId = seedActiveSalon("Київ", null);
        UUID masterId = seedSalonMasterFor(salonId, "Київ", "4.00");
        // Five distinct names + one duplicate → 5 distinct, 6 rows; cap is 3.
        seedNamedSalonServiceForMaster(masterId, salonId, "Манікюр", "MANICURE", new BigDecimal("200.00"));
        seedNamedSalonServiceForMaster(masterId, salonId, "Педикюр", "PEDICURE", new BigDecimal("300.00"));
        seedNamedSalonServiceForMaster(masterId, salonId, "Стрижка", "HAIRCUT", new BigDecimal("400.00"));
        seedNamedSalonServiceForMaster(masterId, salonId, "Фарбування", "HAIRCUT", new BigDecimal("500.00"));
        seedNamedSalonServiceForMaster(masterId, salonId, "Брови", "BROWS", new BigDecimal("150.00"));
        seedNamedSalonServiceForMaster(masterId, salonId, "Манікюр", "MANICURE", new BigDecimal("210.00")); // dup name

        JsonNode row = singleSalonRow("Київ", null);
        JsonNode names = row.path("serviceNames");
        assertThat(names.isArray())
                .as("salon serviceNames must be a JSON array")
                .isTrue();
        java.util.List<String> values = new java.util.ArrayList<>();
        names.forEach(n -> values.add(n.asText()));
        assertThat(values)
                .as("salon serviceNames is capped at SERVICE_NAME_CAP=3")
                .hasSize(3);
        assertThat(values)
                .as("salon serviceNames is DISTINCT — no duplicate display string")
                .doesNotHaveDuplicates();
        assertThat(values)
                .as("each surfaced name is one of the salon's seeded distinct service names")
                .isSubsetOf("Брови", "Манікюр", "Педикюр", "Стрижка", "Фарбування");
    }

    @Test
    @DisplayName("GET /search/salons — a salon whose only service has an ACTIVE definition but an "
            + "INACTIVE assignment is not a search result (bookability, 2026-10-05)")
    void should_excludeSalon_when_onlyServiceAssignmentIsInactive() throws Exception {
        UUID salonId = seedActiveSalon("Київ", null);
        UUID masterId = seedSalonMasterFor(salonId, "Київ", "4.00");
        seedSalonServiceForMaster(masterId, salonId, "MANICURE", "FIXED",
                new BigDecimal("300.00"), null, true, false);

        JsonNode data = salonSearch("?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20");

        assertThat(salonIds(data)).doesNotContain(salonId.toString());
        assertThat(data.path("totalElements").asLong()).isZero();
    }

    // ── Phase 23.x — rotated-master leak (salon bookable gate correlation) ────────

    @Test
    @DisplayName("GET /search/salons?serviceTypeSlugs=… — a rotated-away master's stale assignment must NOT surface its OLD salon (bookable gate mx.salon_id correlation)")
    void should_excludeRotatedMasterSalon_fromServiceFilteredSearch() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);

        // Salon A owns a type-A def, but its ONLY performing master rotated to salon B
        // (masters.salon_id = B) while keeping an ACTIVE assignment to A's def. The salon bookable gate
        // (mx.salon_id = <salon>.id, added in Phase 23.x to appendSalonBookableGate) must exclude salon A
        // — a rotated master no longer makes its old salon bookable for that service.
        //
        // NOTE: free-slot bookability is deliberately NOT expressed in search SQL
        // (see SearchService#appendSalonBookableGate) — search stays on the coarse gate. This test
        // exercises ONLY the rotated-master correlation, never a fully-booked-out master.
        UUID salonA = seedActiveSalon("Київ", null);
        UUID defA = seedTypedSalonOwnedDef(salonA, "Кератин ротований майстер", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        UUID salonB = seedActiveSalon("Львів", null);
        UUID rotatedMaster = seedSalonMasterFor(salonB, "Львів", "4.00");
        linkMasterToOwnedDef(rotatedMaster, defA, null, true); // active link, but master now in salon B

        // Control — an in-salon active master keeps its salon bookable → PRESENT.
        UUID salonC = seedActiveSalon("Київ", null);
        UUID defC = seedTypedSalonOwnedDef(salonC, "Кератин місцевий майстер", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        UUID masterC = seedSalonMasterFor(salonC, "Київ", "4.00");
        linkMasterToOwnedDef(masterC, defC, null, true);

        JsonNode data = salonSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");

        assertThat(salonIds(data))
                .as("a rotated master's stale assignment must not surface salon A; only the "
                        + "in-salon-master salon C is bookable for the type-A slug")
                .containsExactly(salonC.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/salons (UNFILTERED, ?location.cityId only) — a rotated-away master's stale assignment must NOT leak its OLD salon's serviceNames/price band (projection mad/mm2.salon_id = s.id correlation)")
    void should_notLeakRotatedMasterServiceNamesOrPrice_onUnfilteredCitySearch() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);

        // Salon A (Kyiv) owns a def, but its ONLY performing master ROTATED to salon B (masters.salon_id = B)
        // while keeping an ACTIVE master_services assignment to A's def. This is the exact live-reproduced
        // HIGH leak: on a plain city search (NO slug / q / category / price filter — the projection's
        // price-band lateral + serviceNames lateral still run) salon A must appear (it is an active Kyiv
        // salon) but with an EMPTY serviceNames and a NULL price band — the rotated master no longer
        // belongs to salon A (mad.salon_id = s.id / mm2.salon_id = t.id fails), so A owns no bookable
        // offering. Pre-fix, salon A leaked "Кератин ротований" + a 300.00 band off the rotated master.
        UUID salonA = seedActiveSalon("Київ", null);
        UUID defA = seedTypedSalonOwnedDef(salonA, "Кератин ротований", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        UUID salonB = seedActiveSalon("Львів", null);
        UUID rotatedMaster = seedSalonMasterFor(salonB, "Львів", "4.00");
        linkMasterToOwnedDef(rotatedMaster, defA, null, true); // active link, but master now in salon B
        // Since the bookability decision (2026-10-05) a salon with no bookable master is not listed at
        // all, so salon A gets ONE in-salon bookable master of its own (a 500.00 "Seeded Service …").
        // The leak under test is unchanged: A must be priced and previewed off THAT master only, never
        // off the rotated master's 300.00 «Кератин ротований».
        BookableMasterSeeder.addBookableSalonMaster(jdbcTemplate, salonA);

        // Control — salon C (Kyiv) whose in-salon active master keeps its offering bookable. This proves
        // the correlation does not null EVERY salon's projection — a genuine in-salon master still surfaces.
        UUID salonC = seedActiveSalon("Київ", null);
        UUID defC = seedTypedSalonOwnedDef(salonC, "Кератин місцевий", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        UUID masterC = seedSalonMasterFor(salonC, "Київ", "4.00");
        linkMasterToOwnedDef(masterC, defC, null, true);

        // No slug / q / category / price filter — the unfiltered city projection.
        JsonNode data = salonSearch("?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20");

        assertThat(salonIds(data))
                .as("both Kyiv salons are listed on the unfiltered city search (salon A has its own "
                        + "bookable master; only its rotated-master offering is suppressed)")
                .containsExactlyInAnyOrder(salonA.toString(), salonC.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(2L);

        JsonNode rowA = salonRowById(data, salonA);
        java.util.List<String> namesA = new java.util.ArrayList<>();
        rowA.path("serviceNames").forEach(n -> namesA.add(n.asText()));
        assertThat(namesA)
                .as("rotated-master leak: salon A must NOT preview the rotated master's service — the "
                        + "serviceNames lateral's mm2.salon_id = t.id excludes it")
                .doesNotContain("Кератин ротований")
                .hasSize(1);
        assertThat(new BigDecimal(rowA.path("priceMin").asText()))
                .as("rotated-master leak: salon A's floor comes from its in-salon master (500), never "
                        + "the rotated master's 300 (mad.salon_id = s.id)")
                .isEqualByComparingTo(new BigDecimal("500.00"));
        assertThat(new BigDecimal(rowA.path("priceMax").asText()))
                .isEqualByComparingTo(new BigDecimal("500.00"));

        JsonNode rowC = salonRowById(data, salonC);
        java.util.List<String> namesC = new java.util.ArrayList<>();
        rowC.path("serviceNames").forEach(n -> namesC.add(n.asText()));
        assertThat(namesC)
                .as("control salon C (in-salon active master) still surfaces its bookable service name")
                .containsExactly("Кератин місцевий");
        assertThat(new BigDecimal(rowC.path("priceMin").asText()))
                .as("control salon C prices off its in-salon master's effective price")
                .isEqualByComparingTo(new BigDecimal("300.00"));
        assertThat(new BigDecimal(rowC.path("priceMax").asText()))
                .as("control salon C prices off its in-salon master's effective price")
                .isEqualByComparingTo(new BigDecimal("300.00"));
    }

    /** Returns the single salon row in {@code data} whose {@code salonId} equals {@code salonId}. */
    private JsonNode salonRowById(JsonNode data, UUID salonId) {
        for (JsonNode row : data.path("data")) {
            if (row.path("salonId").asText().equals(salonId.toString())) {
                return row;
            }
        }
        throw new AssertionError("salon row not found for id " + salonId);
    }

    /**
     * Seeds an active, FIXED-priced SALON-owned service definition with an
     * explicit (custom) {@code name} plus an active {@code master_services} link
     * for the given salon master. Used by the salon serviceNames test where the
     * surfaced names must be deterministic.
     */
    private void seedNamedSalonServiceForMaster(UUID masterId, UUID salonId, String serviceName,
                                                String category, BigDecimal basePrice) {
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions " +
                        "(id, owner_type, owner_id, name, category, service_type_id, base_duration_minutes, base_price, price_type, buffer_minutes_after, is_active, created_at, updated_at) " +
                        "VALUES (?, 'SALON', ?, ?, ?, ?, 60, ?, 'FIXED', 0, true, NOW(), NOW())",
                serviceDefId, salonId, serviceName, category, unrelatedServiceTypeId(), basePrice);

        UUID msId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, true, NOW(), NOW())",
                msId, masterId, serviceDefId);
    }

    /**
     * Fetches the single salon row for a city (optionally category-scoped) and
     * returns its JSON node. Asserts exactly one salon is returned so the price
     * assertions are unambiguous.
     */
    private JsonNode singleSalonRow(String city, String category) throws Exception {
        String url = SALONS_URL + "?location.cityId=" + majorCityIdByName(city)
                + (category == null ? "" : "&category=" + category)
                + "&page=0&size=20";
        ResponseEntity<String> response = restTemplate.exchange(
                url, HttpMethod.GET, anonymous(), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("exactly one salon expected for the price-range assertion")
                .isEqualTo(1L);
        return data.path("data").get(0);
    }

    /**
     * Gives a salon master a currently-valid weekly template.
     *
     * <p><b>Required since the 2026-09-13 audit (H4).</b> {@code SalonSearchSql}'s {@code pr}
     * price-band lateral now requires a master to have a non-expired {@code weekly_schedules} row
     * before their band can price the salon — the structural half of the bookability gate the
     * salon CATALOGUE has always applied (Phase 305 D1). A salon master with no schedule at all is
     * not bookable, so search must not advertise their price either; before the fix, search and
     * the catalogue disagreed about exactly that master. See {@code SalonSearchPriceBandIT} cases
     * 21-23 for the pins.
     *
     * <p>Every salon-master seeder in this file calls it, so the salons here keep the price bands
     * their assertions were written against — the behaviour change is about UNSCHEDULED masters,
     * which this file never intended to exercise.
     */
    private void seedUsableScheduleFor(UUID masterId) {
        UUID scheduleId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO weekly_schedules (id, master_id, valid_from, valid_to, created_at, updated_at) " +
                        "VALUES (?, ?, ?, NULL, NOW(), NOW())",
                scheduleId, masterId, java.time.LocalDate.now(java.time.ZoneId.of("Europe/Kyiv")).minusDays(1));
        for (int isoDow = 1; isoDow <= 7; isoDow++) {
            jdbcTemplate.update(
                    "INSERT INTO working_intervals (id, schedule_id, day_of_week, start_time, end_time) " +
                            "VALUES (?, ?, ?, ?, ?)",
                    UUID.randomUUID(), scheduleId, isoDow,
                    java.time.LocalTime.of(9, 0), java.time.LocalTime.of(17, 0));
        }
    }

    /**
     * Seeds an employed SALON_MASTER (+ masters row) attached to an existing
     * {@code salonId} in the given city. Used by the salon-price-range tests:
     * the salon aggregation joins the master's active services via
     * {@code mm.salon.id = s.id}, so the master must carry {@code salon_id}.
     *
     * <p>Also gives the master a usable weekly template via
     * {@link #seedUsableScheduleFor} — required since the 2026-09-13 audit (H4); see that
     * method's javadoc for why.
     */
    private UUID seedSalonMasterFor(UUID salonId, String city, String avgRating) {
        UUID masterUserId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, city, is_active, email_verified) " +
                        "VALUES (?, ?, ?, 'SALON_MASTER', ?, ?, true, true)",
                masterUserId, "price-master-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest", salonId, city);

        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'SALON_MASTER', ?::numeric, 1, true, NOW(), NOW())",
                masterId, masterUserId, salonId, avgRating);
        seedUsableScheduleFor(masterId);
        return masterId;
    }

    /**
     * Seeds a SALON-owned service definition (FIXED or RANGE) plus a
     * {@code master_services} link for the given master. Honours the V67
     * {@code chk_service_def_price_mode} CHECK: FIXED → {@code price_max} NULL;
     * RANGE → {@code price_max} >= {@code base_price}.
     *
     * @param priceType "FIXED" or "RANGE"
     * @param basePrice the floor (FIXED amount / RANGE minimum)
     * @param priceMax  the RANGE ceiling, or {@code null} for FIXED
     * @param defActive service_definitions.is_active
     * @param msActive  master_services.is_active
     */
    private void seedSalonServiceForMaster(UUID masterId, UUID salonId, String category,
                                           String priceType, BigDecimal basePrice,
                                           BigDecimal priceMax, boolean defActive, boolean msActive) {
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions " +
                        "(id, owner_type, owner_id, name, category, service_type_id, base_duration_minutes, base_price, price_type, price_max, buffer_minutes_after, is_active, created_at, updated_at) " +
                        "VALUES (?, 'SALON', ?, ?, ?, ?, 60, ?, ?, ?, 0, ?, NOW(), NOW())",
                serviceDefId, salonId, "Priced Service " + serviceDefId, category,
                unrelatedServiceTypeId(), basePrice, priceType, priceMax, defActive);

        UUID msId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, NOW(), NOW())",
                msId, masterId, serviceDefId, msActive);
    }

    // ── Phase — name / service-name search, serviceNames, sort, salon price ──

    @Test
    @DisplayName("GET /search/masters — ?q matches the master's last name case-insensitively")
    void should_matchMasterByName_caseInsensitively_when_qSupplied() throws Exception {
        UUID match = seedBookableNamedIndependentMaster("Київ", "4.50", "Olena", "Kovalenko");
        seedBookableNamedIndependentMaster("Київ", "4.50", "Ivan", "Petrenko");

        // Lower-case query must still hit "Kovalenko" (ILIKE, case-insensitive).
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?q=kovalenko&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(match.toString());
    }

    @Test
    @DisplayName("GET /search/masters — ?q matches a master via the (custom) service-definition name")
    void should_matchMasterByServiceName_when_qSupplied() throws Exception {
        UUID match = seedNamedIndependentMaster("Київ", "4.50", "Anna", "Koval");
        seedNamedServiceForMaster(match, "Французький манікюр", "MANICURE", new BigDecimal("300.00"));
        seedNamedIndependentMaster("Київ", "4.50", "Boris", "Tkach");

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?q=французький&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(match.toString());
    }

    @Test
    @DisplayName("GET /search/masters — serviceNames carries the custom service-definition names (custom-over-default automatic)")
    void should_populateServiceNames_withCustomNames() throws Exception {
        UUID master = seedNamedIndependentMaster("Київ", "4.50", "Olena", "Master");
        seedNamedServiceForMaster(master, "Авторський манікюр", "MANICURE", new BigDecimal("250.00"));
        seedNamedServiceForMaster(master, "Педикюр SPA", "PEDICURE", new BigDecimal("350.00"));

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode row = objectMapper.readTree(response.getBody()).path("data").path("data").get(0);
        JsonNode names = row.path("serviceNames");
        assertThat(names.isArray()).isTrue();
        java.util.List<String> values = new java.util.ArrayList<>();
        names.forEach(n -> values.add(n.asText()));
        assertThat(values).containsExactlyInAnyOrder("Авторський манікюр", "Педикюр SPA");
    }

    @Test
    @DisplayName("GET /search/masters — a master whose ONLY service assignment is INACTIVE is not "
            + "discoverable (bookability needs an ACTIVE service, 2026-10-05)")
    void should_excludeMaster_when_onlyServiceAssignmentIsInactive() throws Exception {
        UUID masterId = seedBookableNamedIndependentMaster("Київ", "4.50", "Solo", "Master");
        jdbcTemplate.update("UPDATE master_services SET is_active = false WHERE master_id = ?", masterId);

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode page = objectMapper.readTree(response.getBody()).path("data");
        assertThat(masterIds(page)).doesNotContain(masterId.toString());
        assertThat(page.path("totalElements").asLong()).isZero();
    }

    // ── Phase 19.7 regression — category-scoped serviceNames preview ──────────

    @Test
    @DisplayName("GET /search/masters?category=EYELASH — serviceNames lists ONLY the filtered-category names (no foreign-category leak)")
    void should_scopeServiceNamesToFilteredCategory_when_masterHasMultiCategoryServices() throws Exception {
        // ONE master carrying services in TWO categories: 2 in EYELASH, 1 in MAKEUP.
        UUID master = seedNamedIndependentMaster("Київ", "4.50", "Lash", "Master");
        seedNamedServiceForMaster(master, "Ламінування вій №3", "EYELASH", new BigDecimal("400.00"));
        seedNamedServiceForMaster(master, "Ламінування вій №4", "EYELASH", new BigDecimal("450.00"));
        seedNamedServiceForMaster(master, "Макіяж №1", "MAKEUP", new BigDecimal("700.00"));

        // Search the EYELASH category in the seed's city — the WHERE EXISTS keeps the
        // master in (it has an EYELASH service), and the names preview must be scoped.
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ")
                        + "&category=EYELASH&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("category filter keeps the master with an EYELASH service")
                .isEqualTo(1L);
        JsonNode row = data.path("data").get(0);
        assertThat(row.path("masterId").asText()).isEqualTo(master.toString());

        java.util.List<String> names = new java.util.ArrayList<>();
        row.path("serviceNames").forEach(n -> names.add(n.asText()));
        assertThat(names)
                .as("category-filtered card lists ONLY EYELASH names — exactly the two seeded")
                .containsExactlyInAnyOrder("Ламінування вій №3", "Ламінування вій №4");
        assertThat(names)
                .as("the MAKEUP name from another category must NOT leak into an EYELASH-filtered card")
                .doesNotContain("Макіяж №1");
    }

    @Test
    @DisplayName("GET /search/masters (no category) — serviceNames spans ALL categories (no-filter branch stays catalogue-wide)")
    void should_returnAllCategoryServiceNames_when_noCategoryFilter() throws Exception {
        // Same multi-category master; with NO category filter the preview is
        // catalogue-wide and capped at SERVICE_NAME_CAP=3 → all three names surface.
        UUID master = seedNamedIndependentMaster("Київ", "4.50", "Multi", "Master");
        seedNamedServiceForMaster(master, "Ламінування вій №3", "EYELASH", new BigDecimal("400.00"));
        seedNamedServiceForMaster(master, "Ламінування вій №4", "EYELASH", new BigDecimal("450.00"));
        seedNamedServiceForMaster(master, "Макіяж №1", "MAKEUP", new BigDecimal("700.00"));

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode row = objectMapper.readTree(response.getBody()).path("data").path("data").get(0);
        java.util.List<String> names = new java.util.ArrayList<>();
        row.path("serviceNames").forEach(n -> names.add(n.asText()));
        assertThat(names)
                .as("no-filter branch is catalogue-wide — all three names across both categories surface (cap=3)")
                .containsExactlyInAnyOrder("Ламінування вій №3", "Ламінування вій №4", "Макіяж №1");
    }

    @Test
    @DisplayName("GET /search/salons?category=EYELASH — serviceNames is category-scoped (salon-side parity guard)")
    void should_scopeSalonServiceNamesToFilteredCategory_when_salonHasMultiCategoryServices() throws Exception {
        // ONE salon, ONE master carrying services in TWO categories: 2 EYELASH, 1 MAKEUP.
        UUID salonId = seedActiveSalon("Київ", null);
        UUID masterId = seedSalonMasterFor(salonId, "Київ", "4.00");
        seedNamedSalonServiceForMaster(masterId, salonId, "Ламінування вій №3", "EYELASH", new BigDecimal("400.00"));
        seedNamedSalonServiceForMaster(masterId, salonId, "Ламінування вій №4", "EYELASH", new BigDecimal("450.00"));
        seedNamedSalonServiceForMaster(masterId, salonId, "Макіяж №1", "MAKEUP", new BigDecimal("700.00"));

        JsonNode row = singleSalonRow("Київ", "EYELASH");
        java.util.List<String> names = new java.util.ArrayList<>();
        row.path("serviceNames").forEach(n -> names.add(n.asText()));
        assertThat(names)
                .as("salon category-filtered card lists ONLY EYELASH names — exactly the two seeded")
                .containsExactlyInAnyOrder("Ламінування вій №3", "Ламінування вій №4");
        assertThat(names)
                .as("the MAKEUP name from another category must NOT leak into an EYELASH-filtered salon card")
                .doesNotContain("Макіяж №1");
    }

    // ── Phase 19.x — master priceMax (FIXED vs RANGE discriminator) ───────────

    @Test
    @DisplayName("GET /search/masters — priceMax == minEffectivePrice for a single FIXED-price master")
    void should_returnPriceMaxEqualToMin_forSingleFixedPriceMaster() throws Exception {
        UUID master = seedNamedIndependentMaster("Київ", "4.50", "Fixed", "Master");
        // A single FIXED service at 300.00 → both floor and ceiling are 300.00.
        seedNamedServiceForMaster(master, "Манікюр класичний", "MANICURE", new BigDecimal("300.00"));

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode row = objectMapper.readTree(response.getBody()).path("data").path("data").get(0);
        assertThat(new BigDecimal(row.path("minEffectivePrice").asText()))
                .as("FIXED master: minEffectivePrice = 300.00")
                .isEqualByComparingTo(new BigDecimal("300.00"));
        assertThat(new BigDecimal(row.path("priceMax").asText()))
                .as("FIXED master: priceMax collapses to minEffectivePrice (MAX(base_price) = 300.00)")
                .isEqualByComparingTo(new BigDecimal("300.00"));
    }

    @Test
    @DisplayName("GET /search/masters — priceMax > minEffectivePrice for a master carrying a RANGE service")
    void should_returnPriceMaxAboveMin_forRangeMaster() throws Exception {
        UUID master = seedNamedIndependentMaster("Київ", "4.50", "Range", "Master");
        // A RANGE service 200..650 → floor 200.00, ceiling 650.00 (a genuine range).
        seedRangeServiceForMaster(master, "Авторський манікюр", "MANICURE",
                new BigDecimal("200.00"), new BigDecimal("650.00"));

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode row = objectMapper.readTree(response.getBody()).path("data").path("data").get(0);
        BigDecimal min = new BigDecimal(row.path("minEffectivePrice").asText());
        BigDecimal max = new BigDecimal(row.path("priceMax").asText());
        assertThat(min)
                .as("RANGE master: minEffectivePrice = the floor 200.00")
                .isEqualByComparingTo(new BigDecimal("200.00"));
        assertThat(max)
                .as("RANGE master: priceMax = the ceiling 650.00")
                .isEqualByComparingTo(new BigDecimal("650.00"));
        assertThat(max)
                .as("RANGE master: priceMax must strictly exceed minEffectivePrice")
                .isGreaterThan(min);
    }

    @Test
    @DisplayName("GET /search/masters — ?sort=PRICE_ASC orders by ascending minEffectivePrice")
    void should_orderByPriceAscending_when_sortPriceAsc() throws Exception {
        seedMasterWithService("Київ", "4.00", new BigDecimal("500.00"));
        seedMasterWithService("Київ", "4.00", new BigDecimal("100.00"));
        seedMasterWithService("Київ", "4.00", new BigDecimal("300.00"));

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&sort=PRICE_ASC&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode rows = objectMapper.readTree(response.getBody()).path("data").path("data");
        assertThat(new BigDecimal(rows.get(0).path("minEffectivePrice").asText()))
                .isEqualByComparingTo(new BigDecimal("100.00"));
        assertThat(new BigDecimal(rows.get(2).path("minEffectivePrice").asText()))
                .isEqualByComparingTo(new BigDecimal("500.00"));
    }

    @Test
    @DisplayName("GET /search/masters — min_effective_price NULL masters are excluded by a price filter")
    void should_excludeNullPriceMasters_when_priceFilterApplied() throws Exception {
        seedNamedIndependentMaster("Київ", "4.00", "No", "Price");   // no services → NULL price
        seedMasterWithService("Київ", "4.00", new BigDecimal("250.00"));

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?minPrice=100&maxPrice=400&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("NULL min_effective_price fails the range predicate naturally")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/salons — ?minPrice/?maxPrice narrows to salons whose price band overlaps the requested band")
    void should_narrowSalonsByPriceBand_when_priceFilterApplied() throws Exception {
        // Salon A: band 150..200 (overlaps [250,400]? no)
        UUID salonA = seedActiveSalon("Київ", null);
        UUID masterA = seedSalonMasterFor(salonA, "Київ", "4.00");
        seedSalonServiceForMaster(masterA, salonA, "MANICURE", "FIXED",
                new BigDecimal("150.00"), null, true, true);
        // Salon B: band 300..300 (overlaps [250,400]? yes)
        UUID salonB = seedActiveSalon("Київ", null);
        UUID masterB = seedSalonMasterFor(salonB, "Київ", "4.00");
        seedSalonServiceForMaster(masterB, salonB, "MANICURE", "FIXED",
                new BigDecimal("300.00"), null, true, true);

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + majorCityIdByName("Київ")
                        + "&minPrice=250&maxPrice=400&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("only salon B's 300 band overlaps [250,400]")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("salonId").asText()).isEqualTo(salonB.toString());
    }

    @Test
    @DisplayName("GET /search/salons — minPrice above a bookable salon's whole band excludes it; below it "
            + "keeps it (a listed salon always has a band since bookability, 2026-10-05)")
    void should_excludeSalon_when_minPriceAboveItsBand() throws Exception {
        UUID salonId = seedBookableActiveSalon("Київ", null);   // one 500.00 service

        JsonNode above = salonSearch("?location.cityId=" + majorCityIdByName("Київ") + "&minPrice=600&page=0&size=20");
        JsonNode below = salonSearch("?location.cityId=" + majorCityIdByName("Київ") + "&minPrice=100&page=0&size=20");

        assertThat(above.path("totalElements").asLong()).isZero();
        assertThat(salonIds(below)).containsExactly(salonId.toString());
    }

    @Test
    @DisplayName("GET /search/salons — ?q matches the salon name case-insensitively")
    void should_matchSalonByName_caseInsensitively_when_qSupplied() throws Exception {
        UUID glow = seedBookableNamedSalon("Київ", "Glow Studio");
        seedBookableNamedSalon("Київ", "Shine Bar");

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?q=glow&page=0&size=20", HttpMethod.GET, anonymous(), String.class);

        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
        assertThat(data.path("data").get(0).path("salonId").asText()).isEqualTo(glow.toString());
    }

    // ── Regression — salon ?q matches an OFFERED service name (not just s.name) ─
    //
    // Bug: the salon `q` predicate was `s.name ILIKE :q` only. A salon whose
    // business name did NOT contain the typed term, but which offered a service
    // named with that term, was never returned. The fix widened the predicate to
    // `s.name ILIKE :q OR EXISTS(<active master_services → masters →
    // service_definitions WHERE sdq.name ILIKE :q>)`. These tests fail against
    // the pre-fix name-only predicate and pass on the widened query.

    @Test
    @DisplayName("GET /search/salons — regression: ?q matches a salon via an OFFERED service-definition name even when the salon NAME does not contain the term (pre-fix name-only predicate returned 0)")
    void should_matchSalonByServiceName_when_salonNameDoesNotContainTerm() throws Exception {
        // Salon name has NO "balayage"; its offered service does. Pre-fix this
        // salon was invisible for q=balayage (s.name ILIKE only).
        UUID match = seedNamedSalon("Київ", "Downtown Studio");
        UUID matchMaster = seedSalonMasterFor(match, "Київ", "4.00");
        seedNamedSalonServiceForMaster(matchMaster, match, "Balayage Coloring",
                "HAIRCUT", new BigDecimal("900.00"));
        // Control: a salon that matches neither by name nor by service name.
        UUID other = seedNamedSalon("Київ", "Plain Salon");
        UUID otherMaster = seedSalonMasterFor(other, "Київ", "4.00");
        seedNamedSalonServiceForMaster(otherMaster, other, "Classic Haircut",
                "HAIRCUT", new BigDecimal("300.00"));

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?q=balayage&page=0&size=20", HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("a salon offering a service named like the query is discoverable "
                        + "even though its business name does not contain the term — "
                        + "the widened q EXISTS(service-name) predicate")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("salonId").asText()).isEqualTo(match.toString());
    }

    @Test
    @DisplayName("GET /search/salons — ?q matches a salon's offered service name case-insensitively and partially (Cyrillic: service 'Манікюр', q='манік')")
    void should_matchSalonByServiceName_caseInsensitivePartialCyrillic_when_qSupplied() throws Exception {
        UUID match = seedNamedSalon("Київ", "Beauty Hub");
        UUID matchMaster = seedSalonMasterFor(match, "Київ", "4.00");
        seedNamedSalonServiceForMaster(matchMaster, match, "Манікюр",
                "MANICURE", new BigDecimal("250.00"));
        seedNamedSalon("Київ", "Shine Bar");   // no matching service, no matching name

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?q=манік&page=0&size=20", HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("lower-case partial Cyrillic 'манік' must hit the offered service "
                        + "'Манікюр' via ILIKE (case-insensitive, partial, Ukrainian)")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("salonId").asText()).isEqualTo(match.toString());
    }

    @Test
    @DisplayName("GET /search/salons — ?q matches a salon via a BOOKABLE salon-owned service_definition (active def + active master + active link); an inactive def never surfaces")
    void should_matchSalonByServiceName_onBookableActiveDef() throws Exception {
        // Bookable-gate contract (mirrors ServiceRepository.findBookableServicesBySalon):
        // a salon matches ?q via one of its owned services only when that service is
        // actively performed by an active master. Gates:
        //   • active def + active master + active link → MUST surface (bookable)
        //   • inactive def + active master + active link → MUST NOT surface (def is_active)
        UUID bookable = seedSalonWithNamedService("Київ", "Bookable Def Salon", "Microblading",
                true, true, true);      // active def + active master + active link → bookable
        seedSalonWithNamedService("Київ", "Inactive Def Salon", "Microblading",
                true, true, false);     // def inactive → excluded despite active master/link

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?q=microblading&page=0&size=20", HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("only the salon whose owned service is BOOKABLE (active master performs it) "
                        + "surfaces via ?q; an inactive def never surfaces")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("salonId").asText())
                .as("the surfaced salon is the bookable-def one")
                .isEqualTo(bookable.toString());
    }

    // ── Item A — server-side location filtering proof ────────────────────────

    @Test
    @DisplayName("GET /search/masters — location.cityId narrows masters to that city and excludes others (server-side filter proof)")
    void should_narrowMastersByCity_andExcludeOtherCities() throws Exception {
        UUID inKyiv = seedBookableNamedIndependentMaster("Київ", "4.50", "Kyiv", "Master");
        seedBookableNamedIndependentMaster("Львів", "4.90", "Lviv", "Master");

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("server-side city FK filter narrows to Київ only")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(inKyiv.toString());
    }

    // ── QA additions — name-search behavioural gaps (Cyrillic, first-name, literal escape) ─

    @Test
    @DisplayName("GET /search/masters — ?q matches the master's FIRST name case-insensitively (Cyrillic фолд: q=олена matches 'Олена')")
    void should_matchMasterByFirstName_caseInsensitively_cyrillic_when_qSupplied() throws Exception {
        UUID match = seedBookableNamedIndependentMaster("Київ", "4.50", "Олена", "Коваленко");
        seedBookableNamedIndependentMaster("Київ", "4.50", "Іван", "Петренко");

        // Lower-case Cyrillic query must still hit the capitalised first name
        // "Олена" — proves ILIKE case-folds Ukrainian letters, not just ASCII.
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?q=олена&page=0&size=20", HttpMethod.GET,
                anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("Cyrillic ILIKE must case-fold: q=олена matches first name 'Олена'")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(match.toString());
    }

    private static final String SEARCH_AVATAR = "https://cdn.beautica.test/avatars/search-avatar.jpg";

    @Test
    @DisplayName("GET /search/masters — avatarUrl is mapped per row (set -> value, unset -> null), plain listing")
    void should_mapAvatarUrlPerRow_when_mastersListedPlain() throws Exception {
        UUID[] ids = seedAvatarMasters();

        JsonNode rows = objectMapper.readTree(restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class).getBody()).path("data").path("data");

        assertAvatarsForSeeded(rows, ids);
    }

    @Test
    @DisplayName("GET /search/masters — avatarUrl is mapped per row (set -> value, unset -> null), ?q free-text")
    void should_mapAvatarUrlPerRow_when_mastersListedByQ() throws Exception {
        UUID[] ids = seedAvatarMasters();

        JsonNode rows = objectMapper.readTree(restTemplate.exchange(
                MASTERS_URL + "?q=avatar&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class).getBody()).path("data").path("data");

        assertAvatarsForSeeded(rows, ids);
    }

    private UUID[] seedAvatarMasters() {
        UUID withAvatar = seedBookableNamedIndependentMaster("Київ", "4.50", "Avatarella", "Withpic");
        UUID withoutAvatar = seedBookableNamedIndependentMaster("Київ", "4.50", "Avatarina", "Nopic");
        jdbcTemplate.update(
                "UPDATE users SET avatar_url = ? WHERE id = (SELECT user_id FROM masters WHERE id = ?)",
                SEARCH_AVATAR, withAvatar);
        return new UUID[] {withAvatar, withoutAvatar};
    }

    private static void assertAvatarsForSeeded(JsonNode rows, UUID[] ids) {
        java.util.Set<String> seeded = java.util.Set.of(ids[0].toString(), ids[1].toString());
        java.util.List<JsonNode> scoped = new java.util.ArrayList<>();
        rows.forEach(r -> {
            if (seeded.contains(r.path("masterId").asText())) {
                scoped.add(r);
            }
        });

        assertThat(scoped)
                .extracting(r -> r.path("masterId").asText(),
                        r -> r.path("avatarUrl").isNull() ? null : r.path("avatarUrl").asText())
                .containsExactlyInAnyOrder(
                        org.assertj.core.api.Assertions.tuple(ids[0].toString(), SEARCH_AVATAR),
                        org.assertj.core.api.Assertions.tuple(ids[1].toString(), null));
    }

    @Test
    @DisplayName("GET /search/masters — a literal '%' in ?q is escaped (matches a literal percent, NOT used as a wildcard)")
    void should_treatPercentInQ_asLiteral_notWildcard() throws Exception {
        // One master whose last name literally contains '%', one that does not.
        UUID literal = seedBookableNamedIndependentMaster("Київ", "4.50", "Anna", "50%off");
        seedBookableNamedIndependentMaster("Київ", "4.50", "Boris", "Plainname");

        // q="%off" — if '%' were treated as a SQL wildcard, the pattern would be
        // %%off% and match anything ending in "off"; escaped, it matches only the
        // literal "%off" substring, so exactly the one master is returned.
        // Build a concrete URI (not a String template) so RestTemplate does not
        // re-encode the already-encoded '%25' into '%2525' (double-encoding would
        // deliver a literal "%25off" to the server and match nothing).
        ResponseEntity<String> response = restTemplate.exchange(
                rawUri(MASTERS_URL + "?q=" + enc("%off") + "&page=0&size=20"),
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("escaped '%' matches a literal percent — only the '50%off' master, not every '...off'")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(literal.toString());
    }

    @Test
    @DisplayName("GET /search/masters — a literal '_' in ?q is escaped (single-underscore is not the any-char wildcard)")
    void should_treatUnderscoreInQ_asLiteral_notWildcard() throws Exception {
        UUID literal = seedBookableNamedIndependentMaster("Київ", "4.50", "Anna", "a_b");
        // "axb" would be matched by an UNescaped '_' wildcard (a<any>b) — it must NOT match.
        seedBookableNamedIndependentMaster("Київ", "4.50", "Boris", "axb");

        ResponseEntity<String> response = restTemplate.exchange(
                rawUri(MASTERS_URL + "?q=" + enc("a_b") + "&page=0&size=20"),
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("escaped '_' matches a literal underscore — 'a_b' only, never 'axb' via wildcard")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(literal.toString());
    }

    @Test
    @DisplayName("GET /search/salons — a literal '%' in ?q is escaped against the salon name (not a wildcard)")
    void should_treatPercentInSalonQ_asLiteral_notWildcard() throws Exception {
        UUID literal = seedBookableNamedSalon("Київ", "Glow 50%");
        seedBookableNamedSalon("Київ", "Shine Bar 50 off");

        ResponseEntity<String> response = restTemplate.exchange(
                rawUri(SALONS_URL + "?q=" + enc("50%") + "&page=0&size=20"),
                HttpMethod.GET, anonymous(), String.class);

        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.path("totalElements").asLong())
                .as("salon ?q '%' is a literal — only 'Glow 50%' matches")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("salonId").asText()).isEqualTo(literal.toString());
    }

    // ── QA additions — serviceNames DISTINCT + cap-at-3 ──────────────────────

    @Test
    @DisplayName("GET /search/masters — serviceNames is DISTINCT and capped at 3 even when the master has 5 distinct active services")
    void should_capServiceNamesAtThree_andDeduplicate_when_masterHasManyServices() throws Exception {
        UUID master = seedNamedIndependentMaster("Київ", "4.50", "Many", "Services");
        // Five DISTINCT names + one duplicate of the first → 5 distinct, 6 rows.
        seedNamedServiceForMaster(master, "Манікюр класичний", "MANICURE", new BigDecimal("200.00"));
        seedNamedServiceForMaster(master, "Педикюр SPA", "PEDICURE", new BigDecimal("300.00"));
        seedNamedServiceForMaster(master, "Стрижка", "HAIRCUT", new BigDecimal("400.00"));
        seedNamedServiceForMaster(master, "Фарбування", "HAIRCUT", new BigDecimal("500.00"));
        seedNamedServiceForMaster(master, "Брови", "BROWS", new BigDecimal("150.00"));
        seedNamedServiceForMaster(master, "Манікюр класичний", "MANICURE", new BigDecimal("210.00")); // duplicate name

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode row = objectMapper.readTree(response.getBody()).path("data").path("data").get(0);
        JsonNode names = row.path("serviceNames");
        assertThat(names.isArray()).isTrue();
        java.util.List<String> values = new java.util.ArrayList<>();
        names.forEach(n -> values.add(n.asText()));
        // Cap: at most 3 names surface. DISTINCT: no value repeats. Membership:
        // every surfaced name is one of the seeded distinct names (ordering is a
        // deterministic array_agg(... ORDER BY sd.name) slice, but we assert the
        // observable contract — size<=3 + distinct + subset — which survives the
        // post-LIMIT-lateral perf refactor).
        assertThat(values)
                .as("serviceNames is capped at SERVICE_NAME_CAP=3")
                .hasSize(3);
        assertThat(values)
                .as("serviceNames is DISTINCT — no duplicate display string")
                .doesNotHaveDuplicates();
        assertThat(values)
                .as("each surfaced name is one of the master's seeded distinct service names")
                .isSubsetOf("Брови", "Манікюр класичний", "Педикюр SPA", "Стрижка", "Фарбування");
    }

    // ── QA additions — master sort ordering for every enum value ─────────────

    @Test
    @DisplayName("GET /search/masters — ?sort=PRICE_DESC orders by descending minEffectivePrice")
    void should_orderByPriceDescending_when_sortPriceDesc() throws Exception {
        seedMasterWithService("Київ", "4.00", new BigDecimal("100.00"));
        seedMasterWithService("Київ", "4.00", new BigDecimal("500.00"));
        seedMasterWithService("Київ", "4.00", new BigDecimal("300.00"));

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&sort=PRICE_DESC&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode rows = objectMapper.readTree(response.getBody()).path("data").path("data");
        assertThat(new BigDecimal(rows.get(0).path("minEffectivePrice").asText()))
                .as("PRICE_DESC: highest price first")
                .isEqualByComparingTo(new BigDecimal("500.00"));
        assertThat(new BigDecimal(rows.get(2).path("minEffectivePrice").asText()))
                .as("PRICE_DESC: lowest price last")
                .isEqualByComparingTo(new BigDecimal("100.00"));
    }

    @Test
    @DisplayName("GET /search/masters — ?sort=REVIEWS_DESC orders by descending review_count")
    void should_orderByReviewsDescending_when_sortReviewsDesc() throws Exception {
        for (int reviews : new int[] {2, 50, 17}) {
            BookableMasterSeeder.assignNewIndependentService(
                    jdbcTemplate, seedMasterWithReviewCount("Київ", "4.00", reviews));
        }

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&sort=REVIEWS_DESC&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode rows = objectMapper.readTree(response.getBody()).path("data").path("data");
        assertThat(rows.get(0).path("reviewCount").asInt())
                .as("REVIEWS_DESC: most-reviewed first")
                .isEqualTo(50);
        assertThat(rows.get(2).path("reviewCount").asInt())
                .as("REVIEWS_DESC: least-reviewed last")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("GET /search/masters — default sort (no ?sort) orders by descending avg_rating")
    void should_orderByRatingDescending_when_sortOmitted() throws Exception {
        seedMasterWithCity("Київ", "3.80");
        seedMasterWithCity("Київ", "4.90");
        seedMasterWithCity("Київ", "4.20");

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode rows = objectMapper.readTree(response.getBody()).path("data").path("data");
        assertThat(rows.get(0).path("avgRating").asDouble())
                .as("RATING_DESC default: highest rating first")
                .isEqualTo(4.90);
        assertThat(rows.get(2).path("avgRating").asDouble())
                .as("RATING_DESC default: lowest rating last")
                .isEqualTo(3.80);
    }

    // ── QA additions — salon sort (PRICE_ASC / PRICE_DESC by band) ───────────

    @Test
    @DisplayName("GET /search/salons — ?sort=PRICE_ASC orders salons by ascending priceMin band floor")
    void should_orderSalonsByPriceAscending_when_sortPriceAsc() throws Exception {
        UUID cheap = seedSalonWithFixedService("Київ", new BigDecimal("100.00"));
        UUID mid = seedSalonWithFixedService("Київ", new BigDecimal("300.00"));
        UUID dear = seedSalonWithFixedService("Київ", new BigDecimal("500.00"));

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&sort=PRICE_ASC&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode rows = objectMapper.readTree(response.getBody()).path("data").path("data");
        assertThat(rows.size()).isEqualTo(3);
        assertThat(rows.get(0).path("salonId").asText())
                .as("PRICE_ASC: cheapest band floor first")
                .isEqualTo(cheap.toString());
        assertThat(rows.get(2).path("salonId").asText())
                .as("PRICE_ASC: dearest band floor last")
                .isEqualTo(dear.toString());
        // mid sits between — pin it so a stable, total ordering is proven.
        assertThat(rows.get(1).path("salonId").asText()).isEqualTo(mid.toString());
    }

    @Test
    @DisplayName("GET /search/salons — ?sort=PRICE_DESC orders salons by descending lowest price (priceMin)")
    void should_orderSalonsByPriceDescending_when_sortPriceDesc() throws Exception {
        UUID cheap = seedSalonWithFixedService("Київ", new BigDecimal("100.00"));
        UUID dear = seedSalonWithFixedService("Київ", new BigDecimal("500.00"));

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&sort=PRICE_DESC&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        JsonNode rows = objectMapper.readTree(response.getBody()).path("data").path("data");
        assertThat(rows.get(0).path("salonId").asText())
                .as("PRICE_DESC: highest lowest price first")
                .isEqualTo(dear.toString());
        assertThat(rows.get(rows.size() - 1).path("salonId").asText())
                .as("PRICE_DESC: lowest lowest price last")
                .isEqualTo(cheap.toString());
    }

    // ── short ?q → explicit empty page + helper message (defect B) ────────────
    //
    // BEHAVIOUR REVERSAL (locked product decision). This test used to assert that
    // a 1-2 char ?q "normalises to null and returns the full location-scoped
    // result set". That was the defect: ?q=Ру returned all 602 masters, i.e. a
    // DROPPED filter masquerading as "no filter". The 3-char floor stays (a 1-2
    // char term matches no pg_trgm 3-gram and seq-scans a permitAll endpoint) but
    // it is now HONEST — an explicit empty page plus a helper message the mobile
    // client renders. Do not restore the old expectation.

    @Test
    @DisplayName("GET /search/masters — a 1-2 char ?q returns an EXPLICIT empty page + the Ukrainian helper message, never the unfiltered location-scoped set")
    void should_returnEmptyPageWithHelperMessage_when_qBelowMinimumLength() throws Exception {
        // Master in Київ whose name does NOT contain the short term "zz". Under the
        // old normalize-to-null behaviour this row leaked into the response.
        seedNamedIndependentMaster("Київ", "4.50", "Olena", "Kovalenko");

        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&q=zz&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode())
                .as("a short query is a UX affordance, not malformed input — 200, not 400")
                .isEqualTo(HttpStatus.OK);
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.path("message").asText())
                .as("frozen wire contract — the mobile client renders this string verbatim")
                .isEqualTo("Введіть щонайменше 3 символи");
        JsonNode data = body.path("data");
        assertThat(data.path("totalElements").asLong())
                .as("the dropped filter must NOT masquerade as 'no filter' — nothing is returned")
                .isEqualTo(0L);
        assertThat(data.path("data")).isEmpty();
    }

    @Test
    @DisplayName("GET /search/salons — a 1-2 char ?q returns the same explicit empty page + helper message (both endpoints share the contract)")
    void should_returnEmptyPageWithHelperMessage_when_salonQBelowMinimumLength() throws Exception {
        seedActiveSalon("Київ", null);

        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + "?location.cityId=" + majorCityIdByName("Київ") + "&q=zz&page=0&size=20",
                HttpMethod.GET, anonymous(), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.path("message").asText()).isEqualTo("Введіть щонайменше 3 символи");
        assertThat(body.path("data").path("totalElements").asLong()).isEqualTo(0L);
    }

    // ── Phase 20.1 — master per-service filter (FK-only, OR/union) ──────────

    @Test
    @DisplayName("GET /search/masters — FK-only match: a master whose service has service_type_id set (NAME does NOT contain the type name) is returned for that slug")
    void should_returnMaster_when_serviceMatchesByServiceTypeIdFk() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        // Match purely via the FK — the service name deliberately omits "Кератин".
        UUID fkMaster = seedNamedIndependentMaster("Київ", "4.50", "Fk", "Master");
        seedTypedServiceForMaster(fkMaster, "Догляд за волоссям", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);
        // Control: a master with a service that matches NEITHER the FK nor the name.
        // It WOULD be returned without the filter — proving the predicate narrows.
        UUID other = seedNamedIndependentMaster("Київ", "4.50", "Other", "Master");
        seedTypedServiceForMaster(other, "Манікюр класичний", "MANICURE",
                new BigDecimal("250.00"), null, true, true);

        JsonNode data = masterSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("FK branch matches: only the master whose service_type_id = keratin is returned")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(fkMaster.toString());
    }

    @Test
    @DisplayName("GET /search/masters — FK-only: a master whose service carries an UNRELATED service_type_id is NOT returned even when its NAME contains name_uk (substring fallback removed)")
    void should_notReturnMaster_when_serviceMatchesByNameOnly_withNullFk() throws Exception {
        // The service carries an unrelated service_type_id (differs from SLUG_A).
        // The former name-substring fallback is gone, so a name-only match no
        // longer qualifies — only a matching FK does. (Under the pre-V111 schema
        // this row carried a NULL FK; a null argument now resolves to an
        // unrelated seeded type, preserving the FK-only NON-match intent.)
        UUID nameMaster = seedNamedIndependentMaster("Київ", "4.50", "Name", "Master");
        seedTypedServiceForMaster(nameMaster, NAME_UK_A + " преміум", "HAIRCUT",
                new BigDecimal("300.00"), null, true, true);
        UUID other = seedNamedIndependentMaster("Київ", "4.50", "Other", "Master");
        seedTypedServiceForMaster(other, "Педикюр SPA", "PEDICURE",
                new BigDecimal("250.00"), null, true, true);

        JsonNode data = masterSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("unrelated-FK name-only row must NOT match under FK-only matching")
                .isEqualTo(0L);
    }

    @Test
    @DisplayName("GET /search/masters — FK-only: only the FK-tagged master is returned; an unrelated-FK master whose NAME contains name_uk is excluded")
    void should_returnOnlyFkMaster_when_otherMatchesByNameOnly() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID fkMaster = seedNamedIndependentMaster("Київ", "4.50", "Fk", "Master");
        seedTypedServiceForMaster(fkMaster, "Догляд за волоссям", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);   // FK match
        UUID nameMaster = seedNamedIndependentMaster("Київ", "4.50", "Name", "Master");
        seedTypedServiceForMaster(nameMaster, NAME_UK_A + " класичний", "HAIRCUT",
                new BigDecimal("320.00"), null, true, true);      // name only (unrelated FK) — excluded

        JsonNode data = masterSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
        assertThat(masterIds(data))
                .as("FK-only matching returns the FK-tagged master and excludes the unrelated-FK name-only row")
                .containsExactly(fkMaster.toString());
    }

    @Test
    @DisplayName("GET /search/masters — OR/union of two slugs: master offering BOTH returned AND master offering only one also returned")
    void should_returnMastersOfferingAnySlug_when_unionOfTwoSlugs() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID typeIdB = serviceTypeIdBySlug(SLUG_B);
        // Master A offers BOTH service types.
        UUID both = seedNamedIndependentMaster("Київ", "4.50", "Both", "Master");
        seedTypedServiceForMaster(both, "Послуга A1", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);
        seedTypedServiceForMaster(both, "Послуга A2", "INJECTION",
                new BigDecimal("400.00"), typeIdB, true, true);
        // Master B offers only the first — under OR/union it is ALSO returned.
        UUID one = seedNamedIndependentMaster("Київ", "4.50", "One", "Master");
        seedTypedServiceForMaster(one, "Послуга B1", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);

        JsonNode data = masterSearch(
                "?serviceTypeSlugs=" + SLUG_A + "&serviceTypeSlugs=" + SLUG_B + "&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("OR/union semantics: a master matching ANY selected slug is returned (both the both-offering and the one-offering master)")
                .isEqualTo(2L);
        assertThat(masterIds(data))
                .as("both the master offering both slugs and the master offering only one are returned")
                .containsExactlyInAnyOrder(both.toString(), one.toString());
    }

    @Test
    @DisplayName("GET /search/masters — all-unknown: the only selected slug is unresolvable → explicit empty page (NOT unfiltered everything)")
    void should_returnEmpty_when_allSelectedSlugsUnresolvable() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID master = seedNamedIndependentMaster("Київ", "4.50", "Real", "Master");
        seedTypedServiceForMaster(master, "Догляд за волоссям", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);

        // Pattern-valid but absent from the taxonomy. Under OR/union resolveServiceTypes
        // drops it; ALL slugs unknown → Optional.empty() → explicit empty page. It must
        // NOT fall through to the unfiltered "everything" path (the seeded master proves
        // an unfiltered query would return >= 1 row).
        JsonNode data = masterSearch("?serviceTypeSlugs=nonexistent-slug-xyz&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("every selected slug unknown → empty page, not a 500 and not unfiltered everything")
                .isZero();
        assertThat(data.path("data").size()).isZero();
    }

    @Test
    @DisplayName("GET /search/masters — mix valid + unknown: the unknown slug is dropped; masters offering the VALID slug are returned")
    void should_returnMastersOfferingValidSlug_when_mixOfValidAndUnknownSlugs() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        // Master offers the valid slug A — must survive once the unknown slug is dropped.
        UUID valid = seedNamedIndependentMaster("Київ", "4.50", "Valid", "Master");
        seedTypedServiceForMaster(valid, "Догляд за волоссям", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);
        // Control: matches NEITHER the valid slug FK nor its name → excluded (proves the
        // surviving slug still narrows; the unknown slug neither errors nor widens).
        UUID other = seedNamedIndependentMaster("Київ", "4.50", "Other", "Master");
        seedTypedServiceForMaster(other, "Манікюр класичний", "MANICURE",
                new BigDecimal("250.00"), null, true, true);

        JsonNode data = masterSearch("?serviceTypeSlugs=" + SLUG_A
                + "&serviceTypeSlugs=nonexistent-slug-xyz&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("unknown slug dropped; the valid-slug disjunction still matches the offering master only")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(valid.toString());
    }

    @Test
    @DisplayName("GET /search/masters — matchedServiceNames present (distinct, capped at 3) when filtering; EMPTY when no serviceTypeSlugs")
    void should_populateMatchedServiceNames_whenFiltering_andEmptyOtherwise() throws Exception {
        // V121 (commit 274f15e; its index is replaced by V233's ux_service_def_owner_type_duration_name_active,
        // which still forbids same-type copies sharing duration + name) forbade two+ active
        // service_definitions sharing one service_type_id for the same owner — the original fixture
        // seeded all four names under the SAME typeIdA. Rewritten to use FOUR DISTINCT searchable
        // types instead, filtered together via serviceTypeSlugs' OR/union semantics (a provider
        // matches if it offers ANY selected type — see
        // should_returnMastersOfferingAnySlug_when_unionOfTwoSlugs): the union of all four types still
        // yields exactly this one master with four matching services, exercising the identical
        // matchedServiceNames cap/distinct code path.
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID typeIdB = serviceTypeIdBySlug(SLUG_B);
        UUID typeIdSearch = serviceTypeIdBySlug(SLUG_SEARCH);
        String slugD = nextSearchableSlug();
        UUID typeIdD = serviceTypeIdBySlug(slugD);
        UUID master = seedNamedIndependentMaster("Київ", "4.50", "Matched", "Master");
        // Four DISTINCT matching service names, each on its own distinct type → cap to 3, distinct.
        seedTypedServiceForMaster(master, "Догляд Альфа", "HAIRCUT", new BigDecimal("300.00"), typeIdA, true, true);
        seedTypedServiceForMaster(master, "Догляд Бета", "HAIRCUT", new BigDecimal("310.00"), typeIdB, true, true);
        seedTypedServiceForMaster(master, "Догляд Гамма", "HAIRCUT", new BigDecimal("320.00"), typeIdSearch, true, true);
        seedTypedServiceForMaster(master, "Догляд Дельта", "HAIRCUT", new BigDecimal("330.00"), typeIdD, true, true);

        // Filtering (union of all four types) → matchedServiceNames populated.
        JsonNode filtered = masterSearch("?serviceTypeSlugs=" + SLUG_A + "&serviceTypeSlugs=" + SLUG_B
                + "&serviceTypeSlugs=" + SLUG_SEARCH + "&serviceTypeSlugs=" + slugD + "&page=0&size=20");
        JsonNode matched = filtered.path("data").get(0).path("matchedServiceNames");
        assertThat(matched.isArray()).as("matchedServiceNames is a JSON array").isTrue();
        java.util.List<String> matchedNames = new java.util.ArrayList<>();
        matched.forEach(n -> matchedNames.add(n.asText()));
        assertThat(matchedNames)
                .as("matchedServiceNames is capped at SERVICE_NAME_CAP=3 and distinct")
                .hasSize(3)
                .doesNotHaveDuplicates()
                .isSubsetOf("Догляд Альфа", "Догляд Бета", "Догляд Гамма", "Догляд Дельта");

        // Neither serviceTypeSlugs NOR q → matchedServiceNames empty (card falls back
        // to serviceNames). Scope note: a free-text `q` ALSO populates this field (see
        // should_populateMatchedServiceNames_when_masterQMatchesServiceName), so this
        // request must omit BOTH filters — it is not the "no serviceTypeSlugs" case
        // alone, and the assertion below deliberately does not claim to be.
        JsonNode unfiltered = masterSearch("?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20");
        assertThat(unfiltered.path("data").get(0).path("matchedServiceNames").size())
                .as("matchedServiceNames is empty when NO explaining filter is active — neither a "
                        + "serviceTypeSlugs filter nor a free-text q")
                .isZero();
    }

    @Test
    @DisplayName("GET /search/masters — inactive exclusion: a master matched only via an inactive master_service or inactive service_definition is NOT returned")
    void should_excludeMaster_when_onlyInactiveLayerMatchesSlug() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        // Master 1: service_definition inactive (FK matches but def is_active = false).
        UUID inactiveDef = seedNamedIndependentMaster("Київ", "4.50", "InactiveDef", "Master");
        seedTypedServiceForMaster(inactiveDef, "Догляд за волоссям", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, false, true);
        // Master 2: master_services link inactive (FK matches but link is_active = false).
        UUID inactiveLink = seedNamedIndependentMaster("Київ", "4.50", "InactiveLink", "Master");
        seedTypedServiceForMaster(inactiveLink, "Догляд за волоссям", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, false);

        JsonNode data = masterSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("the per-slug EXISTS requires master_services.is_active AND service_definitions.is_active")
                .isZero();
    }

    @Test
    @DisplayName("GET /search/masters — composition: serviceTypeSlugs + category + price together narrow to the single fully-matching master")
    void should_narrowByServiceTypeSlugsCategoryAndPrice_when_combined() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        // m1 — matches every predicate.
        UUID m1 = seedNamedIndependentMaster("Київ", "4.50", "Full", "Match");
        seedTypedServiceForMaster(m1, "Догляд за волоссям", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);
        // m2 — right slug + price, WRONG category (MANICURE) → fails category EXISTS.
        UUID m2 = seedNamedIndependentMaster("Київ", "4.50", "Wrong", "Category");
        seedTypedServiceForMaster(m2, "Догляд інший", "MANICURE",
                new BigDecimal("300.00"), typeIdA, true, true);
        // m3 — right slug + category, price 50 BELOW the floor → fails price.
        UUID m3 = seedNamedIndependentMaster("Київ", "4.50", "Too", "Cheap");
        seedTypedServiceForMaster(m3, "Догляд дешевий", "HAIRCUT",
                new BigDecimal("50.00"), typeIdA, true, true);
        // m4 — right category + price, NO slug match (unrelated FK, neutral name).
        UUID m4 = seedNamedIndependentMaster("Київ", "4.50", "No", "Slug");
        seedTypedServiceForMaster(m4, "Стрижка проста", "HAIRCUT",
                new BigDecimal("300.00"), null, true, true);

        JsonNode data = masterSearch("?serviceTypeSlugs=" + SLUG_A
                + "&category=HAIRCUT&minPrice=100.00&maxPrice=500.00&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("only the master matching slug AND category AND price survives all three predicates")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("masterId").asText()).isEqualTo(m1.toString());
    }

    // ── Regression — per-slug scoped price band (FIXED vs RANGE) ─────────────
    //
    // Bug: search returned the master's WHOLE-CATALOGUE price band instead of the
    // band scoped to the active serviceTypeSlugs filter. A master with a FIXED 500
    // service on slug A and a RANGE 800..4000 service on slug B returned
    // minEffectivePrice=500 / priceMax=4000 for BOTH slug filters (and for A the
    // floor leaked the 500 FIXED while the ceiling leaked the 4000 RANGE).
    //
    // This test FAILS against the old whole-catalogue logic (slug A would project
    // priceMax=4000, slug B would project minEffectivePrice=500) and PASSES against
    // the SearchService fix, where the `sn` price lateral computes a slug-scoped
    // MIN + MAX and minEffectivePrice sources from sn.price_min when a filter is
    // active. No existing price test exercised a master holding BOTH a FIXED and a
    // RANGE service under DIFFERENT slugs, so the suite missed it.

    @Test
    @DisplayName("GET /search/masters?serviceTypeSlugs=… — regression: the displayed price band is scoped to the matched service-type — a master with a FIXED 500 on slug A and a RANGE 800..4000 on slug B shows 500/500 for A, 800/4000 for B, and the 500/4000 whole-catalogue band only when unfiltered")
    void should_scopeMasterPriceBand_toActiveServiceTypeSlug_acrossFixedAndRange() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID typeIdB = serviceTypeIdBySlug(SLUG_B);
        UUID master = seedNamedIndependentMaster("Київ", "4.50", "Scoped", "Band");
        // Slug A: FIXED 500 (floor == ceiling == 500). Neutral name → FK-only match,
        // never the other slug's name_uk.
        seedTypedServiceForMaster(master, "Послуга Фікс A", "HAIRCUT",
                "FIXED", new BigDecimal("500.00"), null, typeIdA, true, true);
        // Slug B: RANGE 800..4000 (floor 800, ceiling 4000).
        seedTypedServiceForMaster(master, "Послуга Діапазон B", "INJECTION",
                "RANGE", new BigDecimal("800.00"), new BigDecimal("4000.00"), typeIdB, true, true);

        // ── slug A → the FIXED service's single price: 500 / 500 ─────────────
        JsonNode aRow = masterSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20")
                .path("data").get(0);
        assertThat(new BigDecimal(aRow.path("minEffectivePrice").asText()))
                .as("slug A floor = the matched FIXED 500 (pre-fix this was the catalogue MIN, also 500 — but the ceiling leaked)")
                .isEqualByComparingTo(new BigDecimal("500.00"));
        assertThat(new BigDecimal(aRow.path("priceMax").asText()))
                .as("slug A ceiling = the matched FIXED 500, NOT the off-slug RANGE 4000 (the bug)")
                .isEqualByComparingTo(new BigDecimal("500.00"));

        // ── slug B → the RANGE service's band: 800 / 4000 ────────────────────
        JsonNode bRow = masterSearch("?serviceTypeSlugs=" + SLUG_B + "&page=0&size=20")
                .path("data").get(0);
        assertThat(new BigDecimal(bRow.path("minEffectivePrice").asText()))
                .as("slug B floor = the matched RANGE floor 800, NOT the off-slug FIXED 500 (the bug)")
                .isEqualByComparingTo(new BigDecimal("800.00"));
        assertThat(new BigDecimal(bRow.path("priceMax").asText()))
                .as("slug B ceiling = the matched RANGE ceiling 4000")
                .isEqualByComparingTo(new BigDecimal("4000.00"));

        // ── no filter → whole-catalogue band 500 / 4000 (preserved) ──────────
        JsonNode allRow = masterSearch("?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20")
                .path("data").get(0);
        assertThat(new BigDecimal(allRow.path("minEffectivePrice").asText()))
                .as("unfiltered floor = catalogue MIN(500, 800) = 500 (whole-catalogue behaviour preserved)")
                .isEqualByComparingTo(new BigDecimal("500.00"));
        assertThat(new BigDecimal(allRow.path("priceMax").asText()))
                .as("unfiltered ceiling = catalogue MAX(FIXED 500, RANGE 4000) = 4000")
                .isEqualByComparingTo(new BigDecimal("4000.00"));
    }

    // ── Phase 20.2/20.3 — salon per-service filter ───────────────────────────

    @Test
    @DisplayName("GET /search/salons — FK-only: a salon whose active master offers a service tagged with the type FK is returned; an unrelated-FK name-only match is excluded")
    void should_returnSalon_when_activeMasterOffersMatchingService() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        // Salon matched via FK (name omits "Кератин").
        UUID salonFk = seedActiveSalon("Київ", null);
        UUID masterFk = seedSalonMasterFor(salonFk, "Київ", "4.00");
        seedTypedSalonServiceForMaster(masterFk, salonFk, "Догляд за волоссям", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);
        // Salon whose match would ONLY be by name (unrelated FK) — excluded under FK-only.
        UUID salonName = seedActiveSalon("Київ", null);
        UUID masterName = seedSalonMasterFor(salonName, "Київ", "4.00");
        seedTypedSalonServiceForMaster(masterName, salonName, NAME_UK_A + " Lux", "HAIRCUT",
                new BigDecimal("320.00"), null, true, true);
        // Control salon offering nothing matching — would appear without the filter.
        UUID other = seedActiveSalon("Київ", null);
        UUID otherMaster = seedSalonMasterFor(other, "Київ", "4.00");
        seedTypedSalonServiceForMaster(otherMaster, other, "Манікюр", "MANICURE",
                new BigDecimal("250.00"), null, true, true);

        JsonNode data = salonSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("salon filter matches via the master's service FK only; the name-only and control salons are excluded")
                .isEqualTo(1L);
        assertThat(salonIds(data)).containsExactly(salonFk.toString());
    }

    // ── Substring-name false-positive regression (the reported bug) ──────────────
    // On the OLD substring-fallback code the per-slug predicate was
    //   sd.service_type_id = :stId  OR  sd.name ILIKE :stName   (:stName = '%Корекція%')
    // so a salon whose ONLY service was a beard-correction service literally named
    // "Корекція бороди" (FK = beard-correction, NOT brows-correction) matched the
    // '%Корекція%' branch and was wrongly returned for a brows-correction search.
    // The fix made the predicate FK-only, so that salon is now correctly excluded.
    // These two tests would FAIL on the old code (asserting ABSENT) and pass on fixed.

    @Test
    @DisplayName("GET /search/salons — false-positive regression: a salon whose only service is beard-correction ('Корекція бороди', FK≠brows) is EXCLUDED from a brows-correction search (name substring '%Корекція%' no longer leaks); the genuine brows-correction salon is returned with the correct matched line")
    void should_excludeSubstringNameFalsePositiveSalon_when_filteringBySiblingCorrectionSlug() throws Exception {
        UUID browsTypeId = serviceTypeIdBySlug(SLUG_SEARCH);            // "Корекція"
        UUID beardTypeId = serviceTypeIdBySlug(SLUG_SUBSTRING_SIBLING); // "Корекція бороди"
        // Sanity: the two slugs resolve to DIFFERENT service types (FK must diverge
        // for the exclusion to be meaningful — otherwise there is no false positive).
        assertThat(beardTypeId)
                .as("brows-correction and beard-correction must be distinct seeded types")
                .isNotEqualTo(browsTypeId);

        // FALSE POSITIVE: only service is beard-correction, name literally contains
        // the searched type's name_uk ("Корекція"). Old ILIKE '%Корекція%' matched it.
        UUID falsePositive = seedActiveSalon("Київ", null);
        UUID fpMaster = seedSalonMasterFor(falsePositive, "Київ", "4.00");
        seedTypedSalonServiceForMaster(fpMaster, falsePositive, NAME_SUBSTRING_SIBLING, "HAIRCUT",
                new BigDecimal("300.00"), beardTypeId, true, true);

        // TRUE POSITIVE (control): genuinely offers a brows-correction service via FK.
        UUID truePositive = seedActiveSalon("Київ", null);
        UUID tpMaster = seedSalonMasterFor(truePositive, "Київ", "4.00");
        seedTypedSalonServiceForMaster(tpMaster, truePositive, NAME_TRUE_POSITIVE, "HAIRCUT",
                new BigDecimal("320.00"), browsTypeId, true, true);

        JsonNode data = salonSearch("?serviceTypeSlugs=" + SLUG_SEARCH + "&page=0&size=20");

        assertThat(data.path("totalElements").asLong())
                .as("FK-only matching returns only the genuine brows salon; the beard-correction "
                        + "salon whose name contains 'Корекція' is no longer a false positive")
                .isEqualTo(1L);
        assertThat(salonIds(data))
                .as("the substring-name false-positive salon is EXCLUDED; the FK-true salon is returned")
                .containsExactly(truePositive.toString());

        // Matched-names lateral shares the same helper as the selection predicate, so
        // it must agree: the true-positive salon's line reflects its brows service, and
        // the excluded salon (and its 'Корекція бороди' name) never appears.
        java.util.List<String> matchedNames = new java.util.ArrayList<>();
        data.path("data").get(0).path("matchedServiceNames").forEach(n -> matchedNames.add(n.asText()));
        assertThat(matchedNames)
                .as("matched line reflects the FK-matched brows service, never the excluded beard one")
                .containsExactly(NAME_TRUE_POSITIVE)
                .doesNotContain(NAME_SUBSTRING_SIBLING);
    }

    @Test
    @DisplayName("GET /search/masters — false-positive regression (master analog): a master whose only service is beard-correction ('Корекція бороди', FK≠brows) is EXCLUDED from a brows-correction search; the genuine brows-correction master is returned (master search shares the FK-only helper)")
    void should_excludeSubstringNameFalsePositiveMaster_when_filteringBySiblingCorrectionSlug() throws Exception {
        UUID browsTypeId = serviceTypeIdBySlug(SLUG_SEARCH);            // "Корекція"
        UUID beardTypeId = serviceTypeIdBySlug(SLUG_SUBSTRING_SIBLING); // "Корекція бороди"
        assertThat(beardTypeId)
                .as("brows-correction and beard-correction must be distinct seeded types")
                .isNotEqualTo(browsTypeId);

        // FALSE POSITIVE: only service is beard-correction, name contains "Корекція".
        UUID falsePositive = seedNamedIndependentMaster("Київ", "4.50", "Beard", "Master");
        seedTypedServiceForMaster(falsePositive, NAME_SUBSTRING_SIBLING, "HAIRCUT",
                new BigDecimal("300.00"), beardTypeId, true, true);
        // TRUE POSITIVE (control): genuinely offers brows-correction via FK.
        UUID truePositive = seedNamedIndependentMaster("Київ", "4.50", "Brows", "Master");
        seedTypedServiceForMaster(truePositive, NAME_TRUE_POSITIVE, "HAIRCUT",
                new BigDecimal("320.00"), browsTypeId, true, true);

        JsonNode data = masterSearch("?serviceTypeSlugs=" + SLUG_SEARCH + "&page=0&size=20");

        assertThat(data.path("totalElements").asLong())
                .as("FK-only matching returns only the genuine brows master; the beard-correction "
                        + "master whose name contains 'Корекція' is no longer a false positive")
                .isEqualTo(1L);
        assertThat(masterIds(data))
                .as("the substring-name false-positive master is EXCLUDED; the FK-true master is returned")
                .containsExactly(truePositive.toString());

        java.util.List<String> matchedNames = new java.util.ArrayList<>();
        data.path("data").get(0).path("matchedServiceNames").forEach(n -> matchedNames.add(n.asText()));
        assertThat(matchedNames)
                .as("matched line reflects the FK-matched brows service, never the excluded beard one")
                .containsExactly(NAME_TRUE_POSITIVE)
                .doesNotContain(NAME_SUBSTRING_SIBLING);
    }

    @Test
    @DisplayName("GET /search/salons — OR/union of two slugs at salon granularity: salon offering BOTH AND salon offering only one are both returned")
    void should_returnSalonsOfferingAnySlug_when_unionOfTwoSlugs() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID typeIdB = serviceTypeIdBySlug(SLUG_B);
        UUID salonBoth = seedActiveSalon("Київ", null);
        UUID masterBoth = seedSalonMasterFor(salonBoth, "Київ", "4.00");
        seedTypedSalonServiceForMaster(masterBoth, salonBoth, "Послуга A1", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);
        seedTypedSalonServiceForMaster(masterBoth, salonBoth, "Послуга A2", "INJECTION",
                new BigDecimal("400.00"), typeIdB, true, true);
        UUID salonOne = seedActiveSalon("Київ", null);
        UUID masterOne = seedSalonMasterFor(salonOne, "Київ", "4.00");
        seedTypedSalonServiceForMaster(masterOne, salonOne, "Послуга B1", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);

        JsonNode data = salonSearch(
                "?serviceTypeSlugs=" + SLUG_A + "&serviceTypeSlugs=" + SLUG_B + "&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("OR/union at salon granularity: a salon offering a service for ANY selected slug is returned")
                .isEqualTo(2L);
        assertThat(salonIds(data))
                .as("both the salon offering both slugs and the salon offering only one are returned")
                .containsExactlyInAnyOrder(salonBoth.toString(), salonOne.toString());
    }

    @Test
    @DisplayName("GET /search/salons — mix valid + unknown: the unknown slug is dropped; salons offering the VALID slug are returned")
    void should_returnSalonsOfferingValidSlug_when_mixOfValidAndUnknownSlugs() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        // Salon whose active master offers the valid slug A — survives after the drop.
        UUID validSalon = seedActiveSalon("Київ", null);
        UUID validMaster = seedSalonMasterFor(validSalon, "Київ", "4.00");
        seedTypedSalonServiceForMaster(validMaster, validSalon, "Догляд за волоссям", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);
        // Control salon offering nothing matching the valid slug → excluded.
        UUID other = seedActiveSalon("Київ", null);
        UUID otherMaster = seedSalonMasterFor(other, "Київ", "4.00");
        seedTypedSalonServiceForMaster(otherMaster, other, "Манікюр", "MANICURE",
                new BigDecimal("250.00"), null, true, true);

        JsonNode data = salonSearch("?serviceTypeSlugs=" + SLUG_A
                + "&serviceTypeSlugs=nonexistent-slug-xyz&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("unknown slug dropped; the valid-slug disjunction still matches the offering salon only")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("salonId").asText()).isEqualTo(validSalon.toString());
    }

    @Test
    @DisplayName("GET /search/salons — all-unknown: the only selected slug is unresolvable → explicit empty page (NOT unfiltered everything)")
    void should_returnEmpty_when_allSelectedSalonSlugsUnresolvable() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        // A real, matching salon exists — an unfiltered query would return it, proving
        // the empty result is the explicit empty page, not "no rows seeded".
        UUID salon = seedActiveSalon("Київ", null);
        UUID master = seedSalonMasterFor(salon, "Київ", "4.00");
        seedTypedSalonServiceForMaster(master, salon, "Догляд за волоссям", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);

        JsonNode data = salonSearch("?serviceTypeSlugs=nonexistent-slug-xyz&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("every selected slug unknown → empty page, not unfiltered everything")
                .isZero();
        assertThat(data.path("data").size()).isZero();
    }

    @Test
    @DisplayName("GET /search/salons — per-slug EXISTS surfaces a salon via a BOOKABLE salon-owned service_definition (active def + active master + active link); an inactive def is excluded")
    void should_surfaceSalonBySlug_onBookableActiveDef() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        // Active def + active master + active link → bookable → MUST surface
        // (mirrors ServiceRepository.findBookableServicesBySalon).
        UUID salonBookable = seedActiveSalon("Київ", null);
        UUID bookableMaster = seedSalonMasterFor(salonBookable, "Київ", "4.00");
        seedTypedSalonServiceForMaster(bookableMaster, salonBookable, "Догляд за волоссям",
                "HAIRCUT", new BigDecimal("300.00"), typeIdA, true, true); // defActive=true, msActive=true
        // Inactive def, master active + link active → MUST NOT surface (def is_active gate).
        UUID salonInactiveDef = seedActiveSalon("Київ", null);
        UUID activeMaster = seedSalonMasterFor(salonInactiveDef, "Київ", "4.00");
        seedTypedSalonServiceForMaster(activeMaster, salonInactiveDef, "Догляд за волоссям",
                "HAIRCUT", new BigDecimal("300.00"), typeIdA, false, true); // defActive=false

        JsonNode data = salonSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");
        assertThat(data.path("totalElements").asLong())
                .as("only the salon whose owned service is BOOKABLE (active master performs it) "
                        + "surfaces via the per-slug EXISTS; an inactive def is excluded")
                .isEqualTo(1L);
        assertThat(data.path("data").get(0).path("salonId").asText())
                .isEqualTo(salonBookable.toString());
    }

    @Test
    @DisplayName("GET /search/salons — matchedServiceNames is aggregated across the salon's masters when filtering, and empty when unfiltered")
    void should_aggregateSalonMatchedServiceNames_acrossMasters_whenFiltering() throws Exception {
        // V121 (commit 274f15e; its index is replaced by V233's ux_service_def_owner_type_duration_name_active,
        // which still forbids same-type copies sharing duration + name) forbade two+ active
        // service_definitions sharing one service_type_id for the same owner — the original fixture
        // put BOTH masters' defs under the SAME typeIdA. Rewritten so master2's def carries a DISTINCT
        // searchable type (typeIdB), filtered together via serviceTypeSlugs' OR/union semantics (a
        // provider matches if it offers ANY selected type — see
        // should_returnSalonsOfferingAnySlug_when_unionOfTwoSlugs): the salon still matches exactly
        // once (both defs belong to it) and matchedServiceNames still aggregates both masters' names.
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID typeIdB = serviceTypeIdBySlug(SLUG_B);
        UUID salon = seedActiveSalon("Київ", null);
        UUID master1 = seedSalonMasterFor(salon, "Київ", "4.00");
        UUID master2 = seedSalonMasterFor(salon, "Київ", "4.00");
        seedTypedSalonServiceForMaster(master1, salon, "Догляд М1", "HAIRCUT",
                new BigDecimal("300.00"), typeIdA, true, true);
        seedTypedSalonServiceForMaster(master2, salon, "Догляд М2", "HAIRCUT",
                new BigDecimal("310.00"), typeIdB, true, true);

        JsonNode filtered = salonSearch(
                "?serviceTypeSlugs=" + SLUG_A + "&serviceTypeSlugs=" + SLUG_B + "&page=0&size=20");
        assertThat(filtered.path("totalElements").asLong()).isEqualTo(1L);
        JsonNode matched = filtered.path("data").get(0).path("matchedServiceNames");
        java.util.List<String> matchedNames = new java.util.ArrayList<>();
        matched.forEach(n -> matchedNames.add(n.asText()));
        assertThat(matchedNames)
                .as("matched names span BOTH masters of the salon, distinct and capped at 3")
                .containsExactlyInAnyOrder("Догляд М1", "Догляд М2");

        // Scope note: a free-text `q` ALSO populates this field on the salon side (see
        // should_populateSalonMatchedServiceNames_when_qMatchesServiceName), so this
        // request must omit BOTH the slug filter and `q`.
        JsonNode unfiltered = salonSearch("?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20");
        assertThat(unfiltered.path("data").get(0).path("matchedServiceNames").size())
                .as("matchedServiceNames is empty when NO explaining filter is active — neither a "
                        + "serviceTypeSlugs filter nor a free-text q")
                .isZero();
    }

    @Test
    @DisplayName("GET /search/salons?serviceTypeSlugs=… — regression (salon analog): the salon price band is scoped to the matched service-type — a salon owning a FIXED 500 on slug A and a RANGE 800..4000 on slug B shows priceMin/priceMax 500/500 for A and 800/4000 for B (pre-fix the slug-filtered band leaked the whole-catalogue 500/4000)")
    void should_scopeSalonPriceBand_toActiveServiceTypeSlug_acrossFixedAndRange() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID typeIdB = serviceTypeIdBySlug(SLUG_B);
        // ONE salon owning two BOOKABLE defs (each performed by an active master, no
        // per-master override → effective price = base_price) under two distinct
        // slugs: a FIXED 500 (slug A) and a RANGE 800..4000 (slug B). The
        // appendSalonPriceAggregateLateral scopes the band to the matched slug AND
        // to the performing masters' effective prices.
        UUID salon = seedActiveSalon("Київ", null);
        UUID master = seedSalonMasterFor(salon, "Київ", "4.00");
        UUID defA = seedTypedSalonOwnedDef(salon, "Салон Фікс A", "HAIRCUT",
                "FIXED", new BigDecimal("500.00"), null, typeIdA, true);
        UUID defB = seedTypedSalonOwnedDef(salon, "Салон Діапазон B", "INJECTION",
                "RANGE", new BigDecimal("800.00"), new BigDecimal("4000.00"), typeIdB, true);
        linkMasterToOwnedDef(master, defA, null, true);
        linkMasterToOwnedDef(master, defB, null, true);

        // ── slug A → the FIXED service band: 500 / 500 ───────────────────────
        JsonNode aRow = salonSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20")
                .path("data").get(0);
        assertThat(new BigDecimal(aRow.path("priceMin").asText()))
                .as("slug A salon floor = the matched FIXED 500")
                .isEqualByComparingTo(new BigDecimal("500.00"));
        assertThat(new BigDecimal(aRow.path("priceMax").asText()))
                .as("slug A salon ceiling = the matched FIXED 500, NOT the off-slug RANGE 4000 (the bug)")
                .isEqualByComparingTo(new BigDecimal("500.00"));

        // ── slug B → the RANGE service band: 800 / 4000 ──────────────────────
        JsonNode bRow = salonSearch("?serviceTypeSlugs=" + SLUG_B + "&page=0&size=20")
                .path("data").get(0);
        assertThat(new BigDecimal(bRow.path("priceMin").asText()))
                .as("slug B salon floor = the matched RANGE floor 800, NOT the off-slug FIXED 500 (the bug)")
                .isEqualByComparingTo(new BigDecimal("800.00"));
        assertThat(new BigDecimal(bRow.path("priceMax").asText()))
                .as("slug B salon ceiling = the matched RANGE ceiling 4000")
                .isEqualByComparingTo(new BigDecimal("4000.00"));
    }

    // ── Regression — salon CATEGORY-only filter excludes foreign-category salons ─
    //
    // Bug: the salon category predicate lived ONLY inside the price/name preview
    // LATERAL, never on the outer WHERE. Because that LATERAL is a LEFT JOIN it
    // never removes the salon row, so a salon offering NOTHING in the selected
    // category was still returned — as an empty-name / null-price card. The fix
    // adds a null-gated salon-level `AND (CAST(:category AS text) IS NULL OR
    // EXISTS(... AND sdc.category = :category))` to the outer WHERE of all six
    // salon projection overloads AND their countQueries. These tests fail against
    // the pre-fix query (the foreign-category salon leaks in / inflates the count)
    // and pass on the gated WHERE.

    @Test
    @DisplayName("GET /search/salons?category=HAIRCUT — regression: a salon whose ONLY active services are in a DIFFERENT category is EXCLUDED (pre-fix it leaked in as an empty-name card)")
    void should_excludeSalon_when_offersNothingInFilteredCategory() throws Exception {
        // Salon A — an active master offering two ACTIVE services in category HAIRCUT.
        UUID salonA = seedActiveSalon("Київ", null);
        UUID masterA = seedSalonMasterFor(salonA, "Київ", "4.00");
        seedTypedSalonServiceForMaster(masterA, salonA, "Стрижка жіноча", "HAIRCUT",
                new BigDecimal("400.00"), null, true, true);
        seedTypedSalonServiceForMaster(masterA, salonA, "Фарбування волосся", "HAIRCUT",
                new BigDecimal("900.00"), null, true, true);
        // Salon B — an active master offering ONLY a service in category MANICURE.
        // Pre-fix this salon surfaced for ?category=HAIRCUT with a null price band
        // and empty serviceNames because the category lived only inside the
        // LEFT-JOIN LATERAL, never on the salon's outer WHERE.
        UUID salonB = seedActiveSalon("Київ", null);
        UUID masterB = seedSalonMasterFor(salonB, "Київ", "4.00");
        seedTypedSalonServiceForMaster(masterB, salonB, "Манікюр класичний", "MANICURE",
                new BigDecimal("250.00"), null, true, true);

        JsonNode data = salonSearch("?location.cityId=" + majorCityIdByName("Київ")
                + "&category=HAIRCUT&page=0&size=20");

        assertThat(data.path("totalElements").asLong())
                .as("only salon A offers a HAIRCUT service — salon B (MANICURE-only) must be excluded by the outer-WHERE EXISTS gate")
                .isEqualTo(1L);
        assertThat(salonIds(data))
                .as("the single returned salon is salon A; salon B never leaks in as an empty-name card")
                .containsExactly(salonA.toString());

        JsonNode row = data.path("data").get(0);
        java.util.List<String> names = new java.util.ArrayList<>();
        row.path("serviceNames").forEach(n -> names.add(n.asText()));
        assertThat(names)
                .as("the category-scoped preview lists ONLY salon A's HAIRCUT names — no foreign-category leak")
                .containsExactlyInAnyOrder("Стрижка жіноча", "Фарбування волосся");
    }

    @Test
    @DisplayName("GET /search/salons (no category) — null-gate no-op: BOTH salons returned regardless of which single category each offers")
    void should_returnBothSalons_when_noCategoryFilter() throws Exception {
        // Same two salons as the exclusion test — one HAIRCUT-only, one MANICURE-only.
        UUID salonA = seedActiveSalon("Київ", null);
        UUID masterA = seedSalonMasterFor(salonA, "Київ", "4.00");
        seedTypedSalonServiceForMaster(masterA, salonA, "Стрижка жіноча", "HAIRCUT",
                new BigDecimal("400.00"), null, true, true);
        UUID salonB = seedActiveSalon("Київ", null);
        UUID masterB = seedSalonMasterFor(salonB, "Київ", "4.00");
        seedTypedSalonServiceForMaster(masterB, salonB, "Манікюр класичний", "MANICURE",
                new BigDecimal("250.00"), null, true, true);

        JsonNode data = salonSearch("?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20");

        assertThat(data.path("totalElements").asLong())
                .as("with no category the EXISTS gate is short-circuited by `:category IS NULL` — both salons returned (the null-gate no-op)")
                .isEqualTo(2L);
        assertThat(salonIds(data))
                .as("both the HAIRCUT salon and the MANICURE salon are present when no category narrows the result")
                .containsExactlyInAnyOrder(salonA.toString(), salonB.toString());
    }

    @Test
    @DisplayName("GET /search/salons?category=HAIRCUT&size=2 — countQuery parity: totalElements counts ONLY category-matching salons (the foreign-category salon is absent from the count too — no phantom page)")
    void should_matchCountQueryToFilteredRows_when_categoryFilterPaginated() throws Exception {
        // Three salons each offering an active HAIRCUT service ...
        UUID s1 = seedSalonOfferingCategory("Київ", "HAIRCUT", "Стрижка 1");
        UUID s2 = seedSalonOfferingCategory("Київ", "HAIRCUT", "Стрижка 2");
        UUID s3 = seedSalonOfferingCategory("Київ", "HAIRCUT", "Стрижка 3");
        // ... and one offering ONLY a MANICURE service — it must be excluded from
        // BOTH the page content AND the countQuery. A pre-fix count (EXISTS gate
        // only in the data query) would return 4 and hand an anonymous caller a
        // phantom HAIRCUT page populated by the MANICURE salon.
        UUID manicureOnly = seedSalonOfferingCategory("Київ", "MANICURE", "Манікюр класичний");

        JsonNode data = salonSearch("?location.cityId=" + majorCityIdByName("Київ")
                + "&category=HAIRCUT&page=0&size=2");

        assertThat(data.path("totalElements").asLong())
                .as("countQuery EXISTS-gate parity: exactly the three HAIRCUT salons are counted, not four")
                .isEqualTo(3L);
        assertThat(data.path("totalPages").asInt())
                .as("3 matching rows / size 2 → 2 pages, no phantom page from the foreign-category salon")
                .isEqualTo(2);
        assertThat(data.path("data").size())
                .as("page 0 holds exactly size=2 rows")
                .isEqualTo(2);
        assertThat(salonIds(data))
                .as("every row on the HAIRCUT page is one of the three HAIRCUT salons")
                .isSubsetOf(s1.toString(), s2.toString(), s3.toString());
        assertThat(salonIds(data))
                .as("the MANICURE-only salon must never appear in the HAIRCUT page content")
                .doesNotContain(manicureOnly.toString());
    }

    // ── Regression (reconciled to the BOOKABLE contract) — a salon surfaces on ─
    //    an owned def only when an active master actively performs it.
    //
    // Product model: a salon's client-visible offering = master-performed services
    // only (it mirrors the booking catalogue, ServiceRepository
    // .findBookableServicesBySalon: EXISTS(active master_services on an active
    // master)). An earlier iteration read salon-owned service_definitions directly
    // (owner_type='SALON', no master_services hop), which surfaced UNBOOKABLE owned
    // services a client could never book. The fix re-adds the bookable gate to the
    // 6 SalonRepository projection queries + the SearchService salon laterals.
    //
    // These tests seed a BOOKABLE owned def (active def + active master + active
    // link) as the positive control and pin that (a) it surfaces under
    // category / per-slug filters, (b) its price band = the performing master's
    // effective price, (c) serviceNames lists it — while off-category / unrelated
    // masterless defs stay excluded.

    @Test
    @DisplayName("GET /search/salons?category=NAIL_SERVICE — a salon surfaces via a BOOKABLE owned NAIL_SERVICE def (active master performs it) with the performing master's price band + category-scoped names; an unbookable off-category owned def never leaks, and a different-category salon is excluded")
    void should_surfaceSalonByBookableOwnedDef_underCategoryFilter() throws Exception {
        // Salon A — an active salon with an active master who actively performs a
        // NAIL_SERVICE RANGE 150..600 (no override → effective band 150..600). It
        // also owns an off-category HAIRCUT FIXED 900 that NO master performs
        // (unbookable) → it must never leak into the band or names.
        UUID salonA = seedActiveSalon("Київ", null);
        UUID masterA = seedSalonMasterFor(salonA, "Київ", "4.00");
        UUID nailDef = seedTypedSalonOwnedDef(salonA, "Манікюр гель-лак", "NAIL_SERVICE",
                "RANGE", new BigDecimal("150.00"), new BigDecimal("600.00"), null, true);
        linkMasterToOwnedDef(masterA, nailDef, null, true);
        seedSalonOwnedServiceNoMaster(salonA, "Стрижка жіноча", "HAIRCUT",
                "FIXED", new BigDecimal("900.00"), null, null, true); // unbookable, off-category
        // Salon B — an active salon whose ONLY owned def is in a DIFFERENT category
        // (HAIRCUT). It must be EXCLUDED under ?category=NAIL_SERVICE (negative guard).
        UUID salonB = seedActiveSalon("Київ", null);
        UUID masterB = seedSalonMasterFor(salonB, "Київ", "4.00");
        UUID hairDefB = seedTypedSalonOwnedDef(salonB, "Фарбування волосся", "HAIRCUT",
                "FIXED", new BigDecimal("700.00"), null, null, true);
        linkMasterToOwnedDef(masterB, hairDefB, null, true);

        JsonNode data = salonSearch("?location.cityId=" + majorCityIdByName("Київ")
                + "&category=NAIL_SERVICE&page=0&size=20");

        // (1) The bookable NAIL_SERVICE def surfaces — totalElements must NOT be 0.
        assertThat(data.path("totalElements").asLong())
                .as("salon A surfaces via its BOOKABLE NAIL_SERVICE def (an active master performs it)")
                .isEqualTo(1L);
        assertThat(salonIds(data))
                .as("the single returned salon is salon A; salon B (HAIRCUT-only) is excluded under category=NAIL_SERVICE")
                .containsExactly(salonA.toString());

        JsonNode row = data.path("data").get(0);
        // (2) Non-null priceMin/priceMax derived from the performing master's effective
        // price, category-scoped to NAIL_SERVICE (the unbookable HAIRCUT 900 never leaks).
        assertThat(row.path("priceMin").isNull())
                .as("priceMin is derived from the bookable NAIL_SERVICE def — never null")
                .isFalse();
        assertThat(new BigDecimal(row.path("priceMin").asText()))
                .as("category-scoped priceMin = the NAIL_SERVICE RANGE floor 150.00 (NOT the unbookable HAIRCUT 900)")
                .isEqualByComparingTo(new BigDecimal("150.00"));
        assertThat(new BigDecimal(row.path("priceMax").asText()))
                .as("category-scoped priceMax = the NAIL_SERVICE RANGE ceiling 600.00")
                .isEqualByComparingTo(new BigDecimal("600.00"));

        // (3)/(4) serviceNames is non-empty and lists ONLY the bookable NAIL_SERVICE
        // name — the unbookable off-category HAIRCUT owned def never leaks in.
        java.util.List<String> names = new java.util.ArrayList<>();
        row.path("serviceNames").forEach(n -> names.add(n.asText()));
        assertThat(names)
                .as("serviceNames is category-scoped to the bookable NAIL_SERVICE def only — no unbookable / different-category leak")
                .containsExactly("Манікюр гель-лак");
    }

    @Test
    @DisplayName("GET /search/salons?serviceTypeSlugs=… — the per-slug EXISTS surfaces a salon via a BOOKABLE owned def carrying the slug's service_type_id (active master performs it); matchedServiceNames carries that def's name; an unrelated-type / unbookable salon is excluded")
    void should_surfaceSalonBySlug_onBookableOwnedDef() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        // Salon with a BOOKABLE owned def carrying SLUG_A's service_type_id: an
        // active master actively performs it → the SearchService per-slug EXISTS
        // (bookable-gated) surfaces it.
        UUID salonWithType = seedActiveSalon("Київ", null);
        UUID masterWithType = seedSalonMasterFor(salonWithType, "Київ", "4.00");
        UUID typedDef = seedTypedSalonOwnedDef(salonWithType, "Кератинове відновлення", "HAIRCUT",
                "FIXED", new BigDecimal("800.00"), null, typeIdA, true);
        linkMasterToOwnedDef(masterWithType, typedDef, null, true);
        // A second salon whose owned def carries an unrelated service_type_id and
        // has NO master link → must NOT surface under the SLUG_A filter (both a
        // type mismatch AND unbookable).
        UUID salonNoType = seedActiveSalon("Київ", null);
        seedSalonOwnedServiceNoMaster(salonNoType, "Звичайна стрижка", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, null, true);

        JsonNode data = salonSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");

        assertThat(data.path("totalElements").asLong())
                .as("the salon whose SLUG_A def is BOOKABLE surfaces via the per-slug EXISTS")
                .isEqualTo(1L);
        assertThat(salonIds(data))
                .as("only the salon whose bookable owned def carries SLUG_A's service_type_id is returned")
                .containsExactly(salonWithType.toString());

        java.util.List<String> matched = new java.util.ArrayList<>();
        data.path("data").get(0).path("matchedServiceNames").forEach(n -> matched.add(n.asText()));
        assertThat(matched)
                .as("matchedServiceNames carries the bookable owned def's name")
                .containsExactly("Кератинове відновлення");
    }

    // ── TARGET (TDD, RED) — salon service-type search must gate on the BOOKABLE ──
    //    master assignment, mirroring ServiceRepository.findBookableServicesBySalon.
    //
    // BUG (root-caused by backend-debugger): the salon service-type builders in
    // SearchService query salon-owned service_definitions (owner_type='SALON')
    // WITHOUT joining master_services, so they (1) MATCH salons on services no
    // active master performs (unbookable → false positives); (2) build
    // matchedServiceNames from salon-owned services regardless of master
    // assignment; (3) compute the price band as MIN/MAX(base_price) over
    // salon-owned services, ignoring master_services.price_override and unbookable
    // services. The booking catalogue is correct — it gates on
    //   EXISTS(MasterServiceAssignment msa
    //          WHERE msa.serviceDefinition=sd AND msa.isActive AND msa.master.isActive).
    //
    // These tests encode the CORRECT target behaviour and are RED against the
    // current (unfixed) code. They deliberately CONTRADICT the pre-existing
    // "owner-scoped, ignore master layers" tests above — reconciling those is the
    // fix's job (backend-dev), not this test-first step. Fixtures diverge the
    // correct vs current output observably: salons owning a type-T service but with
    // NO / inactive master assignment, and a salon whose masters' effective prices
    // (price_override) differ from the salon-owned base_price.

    @Test
    @DisplayName("GET /search/salons?serviceTypeSlugs=… — TARGET (bookable gate): a salon that OWNS an active type-T service but has NO active master performing it is ABSENT; a salon whose active master performs it IS returned")
    void should_excludeSalonWithNoActiveMasterPerformingType_when_filteringByServiceType() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);

        // Salon A — owns an ACTIVE type-A service_definition but NO master_services
        // row at all (no master performs it → unbookable). Target: ABSENT (mirror
        // findBookableServicesBySalon's EXISTS(MasterServiceAssignment) gate).
        UUID salonA = seedActiveSalon("Київ", null);
        seedTypedSalonOwnedDef(salonA, "Кератин без майстра", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);

        // Salon B — owns the type-A def AND has an active master actively performing
        // it (active master_services link, active master) → PRESENT (bookable).
        UUID salonB = seedActiveSalon("Київ", null);
        UUID defB = seedTypedSalonOwnedDef(salonB, "Кератин з майстром", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        UUID masterB = seedSalonMasterFor(salonB, "Київ", "4.00");
        linkMasterToOwnedDef(masterB, defB, null, true);

        JsonNode data = salonSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");

        assertThat(salonIds(data))
                .as("bookable gate: only salon B (an active master performs the type-A service) is "
                        + "returned; salon A (owns the service but no active master performs it) must be ABSENT")
                .containsExactly(salonB.toString());
        assertThat(data.path("totalElements").asLong())
                .as("exactly one salon has an active master performing type-A")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/salons?serviceTypeSlugs=… — TARGET (bookable gate): an INACTIVE master_services assignment (is_active=false) does NOT make the salon bookable — it is EXCLUDED")
    void should_excludeSalon_when_onlyTypeServiceAssignmentIsInactive() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);

        // Salon D — owns an ACTIVE type-A def; its ONLY master_services link is
        // is_active=false. Mirrors the catalogue's msa.isActive gate → ABSENT.
        UUID salonD = seedActiveSalon("Київ", null);
        UUID defD = seedTypedSalonOwnedDef(salonD, "Кератин неактивне призначення", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        UUID masterD = seedSalonMasterFor(salonD, "Київ", "4.00");
        linkMasterToOwnedDef(masterD, defD, null, false); // inactive assignment

        // Control — an active master actively performing the type-A def → PRESENT.
        UUID salonB = seedActiveSalon("Київ", null);
        UUID defB = seedTypedSalonOwnedDef(salonB, "Кератин активне призначення", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        UUID masterB = seedSalonMasterFor(salonB, "Київ", "4.00");
        linkMasterToOwnedDef(masterB, defB, null, true);

        JsonNode data = salonSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");

        assertThat(salonIds(data))
                .as("an inactive master_services assignment does not make the salon bookable; "
                        + "only the active-assignment salon B is returned")
                .containsExactly(salonB.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/salons?serviceTypeSlugs=… — TARGET (bookable gate): an assignment on an INACTIVE master (masters.is_active=false) does NOT make the salon bookable — it is EXCLUDED")
    void should_excludeSalon_when_onlyPerformingMasterIsInactive() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);

        // Salon D — owns an ACTIVE type-A def with an ACTIVE assignment, but the
        // performing master is is_active=false → not bookable → ABSENT
        // (mirrors the catalogue's msa.master.isActive gate).
        UUID salonD = seedActiveSalon("Київ", null);
        UUID defD = seedTypedSalonOwnedDef(salonD, "Кератин неактивний майстер", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        UUID masterD = seedSalonMasterFor(salonD, "Київ", "4.00");
        jdbcTemplate.update("UPDATE masters SET is_active = false WHERE id = ?", masterD);
        linkMasterToOwnedDef(masterD, defD, null, true); // active link, inactive master

        // Control — active master actively performing the type-A def → PRESENT.
        UUID salonB = seedActiveSalon("Київ", null);
        UUID defB = seedTypedSalonOwnedDef(salonB, "Кератин активний майстер", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        UUID masterB = seedSalonMasterFor(salonB, "Київ", "4.00");
        linkMasterToOwnedDef(masterB, defB, null, true);

        JsonNode data = salonSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");

        assertThat(salonIds(data))
                .as("an assignment on an inactive master does not make the salon bookable; "
                        + "only the active-master salon B is returned")
                .containsExactly(salonB.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/salons?serviceTypeSlugs=… — TARGET (bookable price band): priceMin/priceMax = min–max of the PERFORMING masters' EFFECTIVE prices (price_override), NOT the salon-owned base_price")
    void should_computeSalonPriceBand_fromPerformingMastersEffectivePrices() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);

        // Salon B — ONE salon-owned type-A def with base_price 4000. TWO active
        // masters perform it with per-master overrides 500 and 900. Target band =
        // MIN(effective)=500 .. MAX(effective)=900 (base_price 4000 must NOT show).
        UUID salonB = seedActiveSalon("Київ", null);
        UUID defB = seedTypedSalonOwnedDef(salonB, "Кератин", "HAIRCUT",
                "FIXED", new BigDecimal("4000.00"), null, typeIdA, true);
        UUID master1 = seedSalonMasterFor(salonB, "Київ", "4.00");
        UUID master2 = seedSalonMasterFor(salonB, "Київ", "4.00");
        linkMasterToOwnedDef(master1, defB, new BigDecimal("500.00"), true);
        linkMasterToOwnedDef(master2, defB, new BigDecimal("900.00"), true);

        JsonNode row = salonSearch("?serviceTypeSlugs=" + SLUG_A + "&page=0&size=20")
                .path("data").get(0);

        assertThat(new BigDecimal(row.path("priceMin").asText()))
                .as("priceMin = MIN of the performing masters' effective prices (override 500), "
                        + "NOT the salon-owned base_price 4000")
                .isEqualByComparingTo(new BigDecimal("500.00"));
        assertThat(new BigDecimal(row.path("priceMax").asText()))
                .as("priceMax = MAX of the performing masters' effective prices (override 900), "
                        + "NOT the salon-owned base_price 4000")
                .isEqualByComparingTo(new BigDecimal("900.00"));
    }

    @Test
    @DisplayName("GET /search/salons?serviceTypeSlugs=… — TARGET (bookable price band): with a single performing master and no override the band collapses to that master's base_price; an UNBOOKABLE owned type-T service does NOT drag the band")
    void should_collapseSalonPriceBand_toBasePrice_ignoringUnbookableOwnedService() throws Exception {
        // V121 (commit 274f15e; its index is replaced by V233's ux_service_def_owner_type_duration_name_active,
        // which still forbids same-type copies sharing duration + name) forbade two+ active
        // service_definitions sharing one service_type_id for the same owner — the original fixture
        // put BOTH defs under the SAME typeIdA. Rewritten so the unbookable def carries a DISTINCT
        // searchable type (typeIdB), filtered together via serviceTypeSlugs' OR/union semantics (a
        // provider matches if it offers ANY selected type — see
        // should_returnSalonsOfferingAnySlug_when_unionOfTwoSlugs). The point survives unchanged: the
        // owned-but-unbookable service is selected by the (wider) filter and must still not drag the band.
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID typeIdB = serviceTypeIdBySlug(SLUG_B);

        UUID salonC = seedActiveSalon("Київ", null);
        // Performed type-A def: base 1500, one active master, no override → effective 1500.
        UUID performed = seedTypedSalonOwnedDef(salonC, "Кератин виконуваний", "HAIRCUT",
                "FIXED", new BigDecimal("1500.00"), null, typeIdA, true);
        UUID masterC = seedSalonMasterFor(salonC, "Київ", "4.00");
        linkMasterToOwnedDef(masterC, performed, null, true);
        // Unbookable type-B def: base 100, NO master performs it → must NOT count in the band.
        seedTypedSalonOwnedDef(salonC, "Кератин без майстра", "HAIRCUT",
                "FIXED", new BigDecimal("100.00"), null, typeIdB, true);

        JsonNode row = salonSearch(
                "?serviceTypeSlugs=" + SLUG_A + "&serviceTypeSlugs=" + SLUG_B + "&page=0&size=20")
                .path("data").get(0);

        assertThat(new BigDecimal(row.path("priceMin").asText()))
                .as("priceMin = the performing master's base_price 1500 — the unbookable owned 100 "
                        + "service must NOT lower the band")
                .isEqualByComparingTo(new BigDecimal("1500.00"));
        assertThat(new BigDecimal(row.path("priceMax").asText()))
                .as("priceMax collapses to the same 1500 (single performing master, no override)")
                .isEqualByComparingTo(new BigDecimal("1500.00"));
    }

    @Test
    @DisplayName("GET /search/salons?serviceTypeSlugs=… — TARGET (matched lines): matchedServiceNames reflects ONLY master-performed type-T services; an unbookable owned type-T service is NOT listed")
    void should_limitSalonMatchedServiceNames_toMasterPerformedServices() throws Exception {
        // V121 (commit 274f15e; its index is replaced by V233's ux_service_def_owner_type_duration_name_active,
        // which still forbids same-type copies sharing duration + name) forbade two+ active
        // service_definitions sharing one service_type_id for the same owner — the original fixture
        // put BOTH defs under the SAME typeIdA. Rewritten so the unbookable def carries a DISTINCT
        // searchable type (typeIdB), filtered together via serviceTypeSlugs' OR/union semantics (a
        // provider matches if it offers ANY selected type — see
        // should_returnSalonsOfferingAnySlug_when_unionOfTwoSlugs). This is exactly what makes the test
        // non-vacuous: the unbookable def IS selected by the (wider) filter and must still be excluded
        // from matchedServiceNames on bookability grounds, not on a type mismatch it no longer has.
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID typeIdB = serviceTypeIdBySlug(SLUG_B);

        UUID salon = seedActiveSalon("Київ", null);
        // Performed type-A def — an active master performs it → must appear.
        UUID performed = seedTypedSalonOwnedDef(salon, "Кератин виконуваний", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        UUID master = seedSalonMasterFor(salon, "Київ", "4.00");
        linkMasterToOwnedDef(master, performed, null, true);
        // Unbookable type-B def — same salon, NO master performs it → must NOT appear.
        seedTypedSalonOwnedDef(salon, "Кератин недоступний", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdB, true);

        JsonNode row = salonSearch(
                "?serviceTypeSlugs=" + SLUG_A + "&serviceTypeSlugs=" + SLUG_B + "&page=0&size=20")
                .path("data").get(0);
        java.util.List<String> matched = new java.util.ArrayList<>();
        row.path("matchedServiceNames").forEach(n -> matched.add(n.asText()));

        assertThat(matched)
                .as("matchedServiceNames lists ONLY the master-performed type-A service; "
                        + "the unbookable owned one is excluded")
                .containsExactly("Кератин виконуваний");
        assertThat(matched)
                .as("the unbookable owned type-A service name must not appear in the matched line")
                .doesNotContain("Кератин недоступний");
    }

    // ── master-side owner gate — a cross-owner assignment must not make a master
    //    discoverable (appendMasterOwnedServiceGate: owner_type AND owner_id) ──────
    //
    // Every OTHER fixture in this class passes masterId == ownerId when seeding a
    // service definition, so no other test can ever build the owner/assignment
    // MISMATCH this gate exists to reject — deleting `AND sd.owner_id = ms.master_id`
    // left the whole suite green. These four tests are the master-side mirror of the
    // salon rotated-master tests above (should_excludeRotatedMasterSalon_*).

    @Test
    @DisplayName("GET /search/masters?q=… (SINGLE token) — an ACTIVE cross-owner assignment to a SALON-owned definition must NOT make an independent master discoverable by that definition's name")
    void should_notDiscoverIndependentMaster_when_singleTokenQMatchesSalonOwnedDefViaStaleAssignment()
            throws Exception {

        // The master owns its OWN active service, so it is genuinely searchable —
        // without this an empty result would be vacuous (a serviceless master is
        // absent for unrelated reasons).
        UUID masterId = seedNamedIndependentMaster("Київ", "4.50", "Ірина", "Стальна");
        seedNamedServiceForMaster(masterId, "Педикюр класичний", "PEDICURE", new BigDecimal("400.00"));

        // A SALON owns this definition; the independent master keeps an ACTIVE
        // master_services row pointing at it — the stale assignment left behind by a
        // master who moved between a salon and solo practice.
        UUID salonId = seedActiveSalon("Київ", null);
        UUID salonDefId = seedTypedSalonOwnedDef(salonId, "Ексклюзивсалон догляд", "HAIRCUT",
                "FIXED", new BigDecimal("900.00"), null, null, true);
        linkMasterToOwnedDef(masterId, salonDefId, null, true);

        // SINGLE token is the path with NO second gate: appendQPredicate returns
        // before emitting the exact group predicate, so the pre-filter's owner gate
        // is the ONLY owner enforcement in the query.
        JsonNode leaked = masterSearchRaw("?q=" + enc("Ексклюзивсалон") + "&page=0&size=20");

        assertThat(masterIds(leaked))
                .as("a SALON-owned definition reached through a stale cross-owner assignment must "
                        + "not make an INDEPENDENT_MASTER discoverable by that definition's name")
                .isEmpty();
        assertThat(leaked.path("totalElements").asLong())
                .as("totalElements must be 0, not merely an empty page")
                .isZero();

        // Discriminator: the SAME master IS reachable through a service it actually
        // owns, so the empty page above is the owner gate — not an unsearchable fixture.
        assertThat(masterIds(masterSearchRaw("?q=" + enc("Педикюр") + "&page=0&size=20")))
                .as("control — the master is discoverable through its OWN service name")
                .containsExactly(masterId.toString());
    }

    @Test
    @DisplayName("GET /search/masters?q=… (SINGLE token) — an ACTIVE assignment to ANOTHER independent master's definition must NOT make this master discoverable (owner_type alone is not enough)")
    void should_notDiscoverIndependentMaster_when_singleTokenQMatchesAnotherMastersOwnedDef()
            throws Exception {

        UUID borrower = seedNamedIndependentMaster("Київ", "4.50", "Ірина", "Стальна");
        seedNamedServiceForMaster(borrower, "Педикюр класичний", "PEDICURE", new BigDecimal("400.00"));

        // owner_type is 'INDEPENDENT_MASTER' here, so the owner_TYPE half of the gate
        // passes for BOTH masters. Only the owner_ID half (sd.owner_id = ms.master_id)
        // can tell them apart — this is precisely the case a gate that checks
        // owner_type alone would leak.
        UUID owner = seedNamedIndependentMaster("Київ", "4.00", "Олег", "Власник");
        UUID ownedByOwner = seedIndependentOwnedDefNoLink(
                owner, "Унікальнечуже плетіння", "HAIRCUT", new BigDecimal("700.00"));

        // The two masters carry an IDENTICAL active assignment to the SAME definition.
        // Ownership is the only difference between them, so the assertion below isolates
        // the owner_id half of the gate and nothing else.
        linkMasterToOwnedDef(owner, ownedByOwner, null, true);
        linkMasterToOwnedDef(borrower, ownedByOwner, null, true);

        JsonNode data = masterSearchRaw("?q=" + enc("Унікальнечуже") + "&page=0&size=20");

        assertThat(masterIds(data))
                .as("both masters have an active assignment to this definition and both are "
                        + "INDEPENDENT_MASTER, so only owner_id can exclude the borrower — the "
                        + "OWNING master alone may be discovered by its definition's name")
                .containsExactly(owner.toString());
    }

    @Test
    @DisplayName("GET /search/masters?q=… (MULTI token) — the exact group predicate's owner gate must reject a cross-owner definition that alone satisfies every token")
    void should_notDiscoverIndependentMaster_when_multiTokenQIsSatisfiedOnlyByCrossOwnerDef()
            throws Exception {

        // This fixture is built so the index-servable PRE-FILTER admits the master on
        // its own services (each token is individually carried by one of them), and
        // ONLY the exact group predicate can reject it. That isolates the group
        // predicate's owner gate (appendMasterOwnedServiceGate on alias sdg) — the
        // single-token tests above cannot reach it, because the short-circuit returns
        // before it is emitted.
        UUID masterId = seedNamedIndependentMaster("Київ", "4.50", "Ірина", "Ковальська");
        seedNamedServiceForMaster(masterId, "Ботокс вій", "LASHES", new BigDecimal("500.00"));
        seedNamedServiceForMaster(masterId, "Щастя для волосся", "HAIRCUT", new BigDecimal("600.00"));

        // A SALON-owned definition that single-handedly satisfies all three tokens,
        // reached only through a stale active assignment.
        UUID salonId = seedActiveSalon("Київ", null);
        UUID salonDefId = seedTypedSalonOwnedDef(salonId, "Ботокс для волосся", "HAIRCUT",
                "FIXED", new BigDecimal("800.00"), null, null, true);
        linkMasterToOwnedDef(masterId, salonDefId, null, true);

        JsonNode data = masterSearchRaw("?q=" + enc("Ботокс для волосся") + "&page=0&size=20");

        assertThat(masterIds(data))
                .as("no OWNED service of this master carries all three tokens; the cross-owner "
                        + "definition that does must be excluded by the group predicate's owner gate")
                .isEmpty();
    }

    @Test
    @DisplayName("GET /search/masters (unfiltered) — serviceNames must not print a cross-owner definition's name on an independent master's card")
    void should_notLeakCrossOwnerServiceName_inMasterServiceNamesPreview() throws Exception {

        UUID masterId = seedNamedIndependentMaster("Київ", "4.50", "Ірина", "Стальна");
        seedNamedServiceForMaster(masterId, "Педикюр класичний", "PEDICURE", new BigDecimal("400.00"));

        UUID salonId = seedActiveSalon("Київ", null);
        UUID salonDefId = seedTypedSalonOwnedDef(salonId, "Ексклюзивсалон догляд", "HAIRCUT",
                "FIXED", new BigDecimal("900.00"), null, null, true);
        linkMasterToOwnedDef(masterId, salonDefId, null, true);

        JsonNode data = masterSearch("?location.cityId=" + majorCityIdByName("Київ") + "&page=0&size=20");
        JsonNode row = data.path("data").get(0);

        java.util.List<String> names = new java.util.ArrayList<>();
        row.path("serviceNames").forEach(n -> names.add(n.asText()));

        assertThat(row.path("masterId").asText()).isEqualTo(masterId.toString());
        assertThat(names)
                .as("the serviceNames lateral carries the same owner gate — a salon's service "
                        + "name must never print on an independent master's public card")
                .containsExactly("Педикюр класичний");
    }

    // ── group-scoped multi-token semantics ────────────────────────────────────────
    //
    // Before these tests EVERY `?q=` in the whole test tree was single-token, so
    // group-scoped vs per-token semantics were indistinguishable by construction.
    // The locked demo-dataset counts («Ботокс для волосся» → 56 masters, not 67)
    // are NOT reproducible here — the ITs seed their own data (see the report note)
    // — so the SEMANTICS are pinned directly instead, on hand-built fixtures that
    // reproduce the exact false-positive shape those counts measured.

    @Test
    @DisplayName("GET /search/masters?q=… — tokens satisfied by TWO DIFFERENT services of one master must NOT match (group-scoped precision fix)")
    void should_notMatchMaster_when_tokensAreSpreadAcrossTwoDifferentServices() throws Exception {

        // The false positive the group-scoped rewrite removed: «Ботокс вій» carries
        // "Ботокс", «Щастя для волосся» carries "для"+"волосся", so the OLD per-token
        // predicate matched this master although it does not offer the service asked for.
        UUID falsePositive = seedNamedIndependentMaster("Київ", "4.90", "Ольга", "Хибна");
        seedNamedServiceForMaster(falsePositive, "Ботокс вій", "LASHES", new BigDecimal("500.00"));
        seedNamedServiceForMaster(falsePositive, "Щастя для волосся", "HAIRCUT", new BigDecimal("600.00"));

        // The true positive: ONE service carries every token.
        UUID truePositive = seedNamedIndependentMaster("Київ", "4.10", "Ніна", "Справжня");
        seedNamedServiceForMaster(truePositive, "Ботокс для волосся", "HAIRCUT", new BigDecimal("700.00"));

        JsonNode data = masterSearchRaw("?q=" + enc("Ботокс для волосся") + "&page=0&size=20");

        assertThat(masterIds(data))
                .as("all tokens must be carried by ONE single service (or the name columns) — a "
                        + "master whose tokens are spread across two services is a false positive")
                .containsExactly(truePositive.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/masters?q=… — two tokens spanning the NAME column and an offered SERVICE name match, and narrow the result vs either token alone")
    void should_matchAndNarrow_when_twoTokensSpanNameAndServiceName() throws Exception {

        // Both masters are called «Олена»; only one offers a manicure.
        UUID manicurist = seedNamedIndependentMaster("Київ", "4.80", "Олена", "Мороз");
        seedNamedServiceForMaster(manicurist, "Манікюр гелевий", "MANICURE", new BigDecimal("450.00"));
        UUID pedicurist = seedNamedIndependentMaster("Київ", "4.70", "Олена", "Бойко");
        seedNamedServiceForMaster(pedicurist, "Педикюр класичний", "PEDICURE", new BigDecimal("400.00"));

        JsonNode nameOnly = masterSearchRaw("?q=" + enc("Олена") + "&page=0&size=20");
        assertThat(masterIds(nameOnly))
                .as("one token by first name alone matches BOTH masters")
                .containsExactlyInAnyOrder(manicurist.toString(), pedicurist.toString());

        JsonNode mixed = masterSearchRaw("?q=" + enc("Олена манікюр") + "&page=0&size=20");
        assertThat(masterIds(mixed))
                .as("adding a service token NARROWS the set — the name token is satisfied by "
                        + "first_name and the service token by that one service (mixed query)")
                .containsExactly(manicurist.toString());
    }

    @Test
    @DisplayName("GET /search/masters?q=… — two tokens both in NAME columns match the one master carrying both; single-token decoys are excluded")
    void should_matchOnlyMasterCarryingBothNameTokens_when_fullNameQueried() throws Exception {

        UUID target = seedBookableNamedIndependentMaster("Київ", "4.90", "Вікторія", "Руденко");
        // Decoys: each carries exactly ONE of the two tokens. Under group-scoped ANDed
        // token semantics neither may match.
        seedBookableNamedIndependentMaster("Київ", "4.80", "Вікторія", "Панченко");
        seedBookableNamedIndependentMaster("Київ", "4.70", "Олег", "Руденко");

        JsonNode data = masterSearchRaw("?q=" + enc("Вікторія Руденко") + "&page=0&size=20");

        assertThat(masterIds(data))
                .as("every token must match — first_name OR last_name per token, ANDed across "
                        + "tokens; a master carrying only one token is not a match")
                .containsExactly(target.toString());
    }

    @Test
    @DisplayName("GET /search/masters?q=… — reversing token ORDER and flipping CASE returns the identical row set")
    void should_returnIdenticalRows_when_tokenOrderReversedAndCaseFlipped() throws Exception {

        UUID target = seedBookableNamedIndependentMaster("Київ", "4.90", "Вікторія", "Руденко");
        seedBookableNamedIndependentMaster("Київ", "4.80", "Вікторія", "Панченко");

        java.util.List<String> natural =
                masterIds(masterSearchRaw("?q=" + enc("Вікторія Руденко") + "&page=0&size=20"));
        java.util.List<String> reversed =
                masterIds(masterSearchRaw("?q=" + enc("Руденко Вікторія") + "&page=0&size=20"));
        java.util.List<String> caseFlipped =
                masterIds(masterSearchRaw("?q=" + enc("руденко ВІКТОРІЯ") + "&page=0&size=20"));

        assertThat(natural).as("baseline").containsExactly(target.toString());
        assertThat(reversed)
                .as("tokens are ANDed, so word order is irrelevant")
                .isEqualTo(natural);
        assertThat(caseFlipped)
                .as("ILIKE is case-insensitive for Cyrillic in both directions")
                .isEqualTo(natural);
    }

    @Test
    @DisplayName("GET /search/masters?q=… — beyond MAX_TOKENS=4 the extra tokens are DROPPED, which can only widen the match, never wrongly empty it")
    void should_dropTokensBeyondCap_when_queryCarriesMoreThanFourTokens() throws Exception {

        // The master satisfies the first FOUR tokens only. A 5th token it cannot
        // satisfy must be discarded by the MAX_TOKENS cap rather than emptying the page.
        UUID target = seedNamedIndependentMaster("Київ", "4.90", "Вікторія", "Руденко");
        seedNamedServiceForMaster(target, "Ботокс для волосся", "HAIRCUT", new BigDecimal("700.00"));

        java.util.List<String> fourTokens = masterIds(
                masterSearchRaw("?q=" + enc("Вікторія Руденко Вікторія Руденко") + "&page=0&size=20"));
        java.util.List<String> sixTokens = masterIds(masterSearchRaw(
                "?q=" + enc("Вікторія Руденко Вікторія Руденко НЕМАЄТАКОГО ТАКОЖНЕМАЄ")
                        + "&page=0&size=20"));

        assertThat(fourTokens)
                .as("the four retained tokens are all satisfied by the name columns")
                .containsExactly(target.toString());
        assertThat(sixTokens)
                .as("tokens past the MAX_TOKENS=4 cap are dropped, so the unsatisfiable 5th/6th "
                        + "terms widen rather than empty the result — identical to the 4-token page")
                .isEqualTo(fourTokens);
    }

    @Test
    @DisplayName("GET /search/masters?q=… — the curly apostrophe U+2019 is folded onto U+0027, so both keyboard forms match the same row")
    void should_matchSameRow_when_apostropheIsStraightOrCurly() throws Exception {

        // Stored with U+0027 here; the other stored forms are covered by the SRCH-60 cases below.
        UUID target = seedBookableNamedIndependentMaster("Київ", "4.90", "В'ячеслав", "Мар'яненко");
        seedBookableNamedIndependentMaster("Київ", "4.80", "Олег", "Безапострофа");

        java.util.List<String> straight =
                masterIds(masterSearchRaw("?q=" + enc("В'ячеслав") + "&page=0&size=20"));
        java.util.List<String> curly =
                masterIds(masterSearchRaw("?q=" + enc("В’ячеслав") + "&page=0&size=20"));

        assertThat(straight)
                .as("U+0027 matches the stored straight apostrophe")
                .containsExactly(target.toString());
        assertThat(curly)
                .as("U+2019 RIGHT SINGLE QUOTATION MARK (the iOS/Android default) is folded onto "
                        + "U+0027 and must reach the identical row")
                .isEqualTo(straight);
    }

    // ── SRCH-60: any apostrophe typed finds any apostrophe stored (phase 781) ─────

    private static final java.util.List<String> APOSTROPHES =
            java.util.List.of("'", "\u2019", "\u02BC", "\u2018", "\u00B4");
    private static final String SEED_TYPE_NAME = "2д об\u02BCєм";

    @Test
    @DisplayName("SRCH-60: a service named from the seed type «2д обʼєм» is found whatever apostrophe is typed, "
            + "for masters and salons, and is named on the card")
    void should_findSeedTypeName_when_anyApostropheTyped() throws Exception {
        UUID typeId = jdbcTemplate.queryForObject(
                "SELECT id FROM service_types WHERE name_uk = ?", UUID.class, SEED_TYPE_NAME);
        UUID masterId = seedNamedIndependentMaster("Київ", "4.90", "Ірина", "Віїна");
        seedTypedServiceForMaster(masterId, SEED_TYPE_NAME, "HAIRCUT", new BigDecimal("500.00"),
                typeId, true, true);
        UUID salonId = seedNamedSalon("Київ", "Aura Corner");
        linkMasterToOwnedDef(seedSalonMasterFor(salonId, "Київ", "4.00"),
                seedTypedSalonOwnedDef(salonId, SEED_TYPE_NAME, "HAIRCUT", "FIXED",
                        new BigDecimal("500.00"), null, typeId, true), null, true);

        for (String form : APOSTROPHES) {
            for (String q : java.util.List.of("об" + form + "єм", "2д об" + form + "єм")) {
                JsonNode masters = masterSearchRaw("?q=" + enc(q) + "&page=0&size=20");
                JsonNode salons = salonSearchRaw("?q=" + enc(q) + "&page=0&size=20");

                assertThat(masterIds(masters)).as("masters, q=%s", q).containsExactly(masterId.toString());
                assertThat(matchedServiceNames(masters.path("data").get(0))).as("masters, q=%s", q)
                        .containsExactly(SEED_TYPE_NAME);
                assertThat(salonIds(salons)).as("salons, q=%s", q).containsExactly(salonId.toString());
                assertThat(matchedServiceNames(salons.path("data").get(0))).as("salons, q=%s", q)
                        .containsExactly(SEED_TYPE_NAME);
            }
        }
    }

    @Test
    @DisplayName("SRCH-60: 5 stored × 5 typed — own service name, master first name and last name")
    void should_matchMasters_forEveryStoredAndTypedApostrophe() throws Exception {
        java.util.List<String> byService = new java.util.ArrayList<>();
        java.util.List<String> byFirstName = new java.util.ArrayList<>();
        java.util.List<String> byLastName = new java.util.ArrayList<>();
        for (String stored : APOSTROPHES) {
            UUID service = seedNamedIndependentMaster("Київ", "4.90", "Ірина", "Проста");
            seedNamedServiceForMaster(service, "Лами об" + stored + "єм", "HAIRCUT", new BigDecimal("500.00"));
            byService.add(service.toString());
            byFirstName.add(seedBookableNamedIndependentMaster(
                    "Київ", "4.80", "Мар" + stored + "ян", "Проста").toString());
            byLastName.add(seedBookableNamedIndependentMaster(
                    "Київ", "4.70", "Ірина", "Дер" + stored + "юга").toString());
        }

        for (String typed : APOSTROPHES) {
            assertThat(masterIds(masterSearchRaw("?q=" + enc("об" + typed + "єм") + "&page=0&size=20")))
                    .as("service name, typed %s", typed).containsExactlyInAnyOrderElementsOf(byService);
            assertThat(masterIds(masterSearchRaw("?q=" + enc("Мар" + typed + "ян") + "&page=0&size=20")))
                    .as("first name, typed %s", typed).containsExactlyInAnyOrderElementsOf(byFirstName);
            assertThat(masterIds(masterSearchRaw("?q=" + enc("Дер" + typed + "юга") + "&page=0&size=20")))
                    .as("last name, typed %s", typed).containsExactlyInAnyOrderElementsOf(byLastName);
        }
    }

    @Test
    @DisplayName("SRCH-60: 5 stored × 5 typed — salon name and salon-owned service name")
    void should_matchSalons_forEveryStoredAndTypedApostrophe() throws Exception {
        java.util.List<String> byName = new java.util.ArrayList<>();
        java.util.List<String> byService = new java.util.ArrayList<>();
        for (String stored : APOSTROPHES) {
            byName.add(seedBookableNamedSalon("Київ", "Сузір" + stored + "я").toString());
            UUID salonId = seedNamedSalon("Київ", "Aura Corner");
            linkMasterToOwnedDef(seedSalonMasterFor(salonId, "Київ", "4.00"),
                    seedTypedSalonOwnedDef(salonId, "Лами об" + stored + "єм", "HAIRCUT", "FIXED",
                            new BigDecimal("500.00"), null, null, true), null, true);
            byService.add(salonId.toString());
        }

        for (String typed : APOSTROPHES) {
            assertThat(salonIds(salonSearchRaw("?q=" + enc("Сузір" + typed + "я") + "&page=0&size=20")))
                    .as("salon name, typed %s", typed).containsExactlyInAnyOrderElementsOf(byName);
            assertThat(salonIds(salonSearchRaw("?q=" + enc("об" + typed + "єм") + "&page=0&size=20")))
                    .as("service name, typed %s", typed).containsExactlyInAnyOrderElementsOf(byService);
        }
    }

    @Test
    @DisplayName("SRCH-60: the apostrophe is not a wildcard — «Марʼя» finds neither «Марія» nor «Мар я»; "
            + "% and _ beside it stay literal")
    void should_notTreatApostropheAsWildcard_when_qHasOne() throws Exception {
        UUID wanted = seedBookableNamedIndependentMaster("Київ", "4.90", "Мар\u2019яна", "Проста");
        seedBookableNamedIndependentMaster("Київ", "4.80", "Марія", "Проста");
        seedBookableNamedIndependentMaster("Київ", "4.70", "Мар яна", "Проста");
        UUID salon = seedBookableNamedSalon("Київ", "Мар\u02BCяна Studio");
        seedBookableNamedSalon("Київ", "Марія Studio");
        UUID literalPercent = seedBookableNamedIndependentMaster("Київ", "4.60", "Об\u2019%єм", "Проста");
        seedBookableNamedIndependentMaster("Київ", "4.50", "Об\u2019ххєм", "Проста");

        assertThat(masterIds(masterSearchRaw("?q=" + enc("Мар'я") + "&page=0&size=20")))
                .containsExactly(wanted.toString());
        assertThat(salonIds(salonSearchRaw("?q=" + enc("Мар'я") + "&page=0&size=20")))
                .containsExactly(salon.toString());
        assertThat(masterIds(masterSearchRaw("?q=" + enc("Об'%єм") + "&page=0&size=20")))
                .containsExactly(literalPercent.toString());
        assertThat(masterIds(masterSearchRaw("?q=" + enc("Об'_єм") + "&page=0&size=20"))).isEmpty();
        assertThat(masterIds(masterSearchRaw("?q=" + enc("Об'\\єм") + "&page=0&size=20"))).isEmpty();
        assertThat(salonIds(salonSearchRaw("?q=" + enc("Мар'_") + "&page=0&size=20"))).isEmpty();
    }

    @Test
    @DisplayName("SRCH-60: an apostrophe query keeps every other filter, two words and paging — masters and salons")
    void should_keepFiltersWordsAndPaging_when_qHasApostrophe() throws Exception {
        UUID typeA = serviceTypeIdBySlug(SLUG_A);
        String name = "Лами об\u2019єм";
        String second = "Лами другі об\u2019єм";
        for (int i = 0; i < 3; i++) {
            UUID master = seedNamedIndependentMaster("Київ", "4.90", "Ірина", "Проста");
            seedTypedServiceForMaster(master, name, "HAIRCUT", new BigDecimal("500.00"), typeA, true, true);
            UUID salon = seedNamedSalon("Київ", "Aura Corner");
            jdbcTemplate.update("UPDATE salons SET avg_rating = 4.90, review_count = 1 WHERE id = ?", salon);
            UUID salonMaster = seedSalonMasterFor(salon, "Київ", "4.90");
            linkMasterToOwnedDef(salonMaster,
                    seedTypedSalonOwnedDef(salon, name, "HAIRCUT", "FIXED",
                            new BigDecimal("500.00"), null, typeA, true), null, true);
            seedNamedServiceForMaster(master, second, "MANICURE", new BigDecimal("500.00"));
            linkMasterToOwnedDef(salonMaster,
                    seedTypedSalonOwnedDef(salon, second, "MANICURE", "FIXED",
                            new BigDecimal("500.00"), null, null, true), null, true);
        }
        UUID decoy = seedNamedIndependentMaster("Київ", "3.00", "Ірина", "Проста");
        seedNamedServiceForMaster(decoy, name, "MANICURE", new BigDecimal("2000.00"));
        UUID decoySalon = seedNamedSalon("Київ", "Aura Corner");
        jdbcTemplate.update("UPDATE salons SET avg_rating = 3.00, review_count = 1 WHERE id = ?", decoySalon);
        linkMasterToOwnedDef(seedSalonMasterFor(decoySalon, "Київ", "3.00"),
                seedTypedSalonOwnedDef(decoySalon, name, "MANICURE", "FIXED",
                        new BigDecimal("2000.00"), null, null, true), null, true);
        String q = "?q=" + enc("об'єм");

        for (String filter : java.util.List.of("&category=HAIRCUT", "&serviceTypeSlugs=" + SLUG_A,
                "&minPrice=400&maxPrice=600", "&minRating=4.5",
                "&category=HAIRCUT&serviceTypeSlugs=" + SLUG_A + "&minPrice=400&maxPrice=600&minRating=4.5")) {
            for (JsonNode page : java.util.List.of(
                    masterSearchRaw(q + filter + "&page=0&size=20"),
                    salonSearchRaw(q + filter + "&page=0&size=20"))) {
                assertThat(page.path("totalElements").asInt()).as(filter).isEqualTo(3);
                boolean narrowed = filter.contains("category") || filter.contains("serviceTypeSlugs");
                for (JsonNode row : page.path("data")) {
                    if (narrowed) {
                        assertThat(matchedServiceNames(row)).as(filter).containsExactly(name);
                    } else {
                        assertThat(matchedServiceNames(row)).as(filter).containsExactlyInAnyOrder(name, second);
                    }
                }
            }
        }
        assertThat(salonSearchRaw("?category=HAIRCUT&minRating=4.5&page=0&size=20").path("totalElements").asInt())
                .isEqualTo(3);
        for (JsonNode row : salonSearchRaw("?category=HAIRCUT&minRating=4.5&page=0&size=20").path("data")) {
            assertThat(matchedServiceNames(row)).as("category + rating, no text").isEmpty();
            assertThat(serviceNames(row)).as("category + rating, no text").containsExactly(name);
        }
        for (JsonNode row : salonSearchRaw("?minRating=4.5&page=0&size=20").path("data")) {
            assertThat(matchedServiceNames(row)).as("rating alone").isEmpty();
            assertThat(serviceNames(row)).as("rating alone").containsExactlyInAnyOrder(name, second);
        }
        assertThat(salonSearchRaw("?minRating=4.5&page=0&size=20").path("totalElements").asInt()).isEqualTo(3);
        assertThat(masterSearchRaw("?q=" + enc("лами об'єм") + "&page=0&size=20")
                .path("totalElements").asInt()).isEqualTo(4);
        assertThat(salonSearchRaw("?q=" + enc("лами об'єм") + "&page=0&size=20")
                .path("totalElements").asInt()).isEqualTo(4);
        assertThat(masterIds(masterSearchRaw("?q=" + enc("педикюр об'єм") + "&page=0&size=20"))).isEmpty();
        assertThat(salonIds(salonSearchRaw("?q=" + enc("педикюр об'єм") + "&page=0&size=20"))).isEmpty();

        for (int number : new int[]{1, 7}) {
            String paging = q + "&page=" + number + "&size=3";
            for (JsonNode page : java.util.List.of(masterSearchRaw(paging), salonSearchRaw(paging))) {
                assertThat(page.path("totalElements").asInt()).as(paging).isEqualTo(4);
                assertThat(page.path("data").size()).as(paging).isEqualTo(number == 1 ? 1 : 0);
            }
        }
    }

    @Test
    @DisplayName("a word the index cannot serve (а'') still has to match: same result without its pre-filter")
    void should_stillRequireUnservableWord_when_preFilterSkipped() throws Exception {
        UUID wanted = seedNamedIndependentMaster("Київ", "4.90", "Ірина", "Проста");
        seedNamedServiceForMaster(wanted, "Манікюр а\u2019\u2019", "MANICURE", new BigDecimal("500.00"));
        UUID other = seedNamedIndependentMaster("Київ", "4.80", "Ірина", "Проста");
        seedNamedServiceForMaster(other, "Манікюр класичний", "MANICURE", new BigDecimal("500.00"));

        assertThat(masterIds(masterSearchRaw("?q=" + enc("манікюр а''") + "&page=0&size=20")))
                .containsExactly(wanted.toString());
    }

    @Test
    @DisplayName("text matching only a service of another category: listed, no matched names, the card shows "
            + "the chosen category")
    void should_nameNoMatch_when_textMatchesOnlyAnotherCategory() throws Exception {
        UUID master = seedNamedIndependentMaster("Київ", "4.90", "Ірина", "Проста");
        seedNamedServiceForMaster(master, "Стрижка", "HAIRCUT", new BigDecimal("500.00"));
        seedNamedServiceForMaster(master, "Педикюр об\u2019єм", "MANICURE", new BigDecimal("500.00"));
        UUID salon = seedNamedSalon("Київ", "Aura Corner");
        UUID salonMaster = seedSalonMasterFor(salon, "Київ", "4.00");
        linkMasterToOwnedDef(salonMaster, seedTypedSalonOwnedDef(salon, "Стрижка", "HAIRCUT", "FIXED",
                new BigDecimal("500.00"), null, null, true), null, true);
        linkMasterToOwnedDef(salonMaster, seedTypedSalonOwnedDef(salon, "Педикюр об\u2019єм", "MANICURE",
                "FIXED", new BigDecimal("500.00"), null, null, true), null, true);
        String q = "?q=" + enc("об'єм") + "&category=HAIRCUT&page=0&size=20";

        for (JsonNode page : java.util.List.of(masterSearchRaw(q), salonSearchRaw(q))) {
            assertThat(page.path("totalElements").asInt()).isEqualTo(1);
            assertThat(matchedServiceNames(page.path("data").get(0))).isEmpty();
            assertThat(serviceNames(page.path("data").get(0))).containsExactly("Стрижка");
        }
    }

    /** Street fields are shown to signed-in callers only, so the whole-card comparison signs in. */
    private HttpHeaders signedInClient() {
        UUID userId = UUID.randomUUID();
        String email = "cards-" + userId + "@beautica.test";
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                + "VALUES (?, ?, 'x', 'CLIENT', true, true)", userId, email);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwtTokenProvider.generateAccessToken(userId, email, Role.CLIENT));
        return headers;
    }

    private JsonNode signedSearch(String url, String encodedQuery, HttpHeaders headers) throws Exception {
        ResponseEntity<String> response = restTemplate.exchange(
                rawUri(url + encodedQuery), HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(response.getBody()).path("data");
    }

    private static java.util.List<String> serviceNames(JsonNode row) {
        java.util.List<String> names = new java.util.ArrayList<>();
        row.path("serviceNames").forEach(node -> names.add(node.asText()));
        return names;
    }

    @Test
    @DisplayName("SRCH-60: the salon static path (q=Лами) and the dynamic path (q=об'єм) give the same cards — "
            + "every sort, two pages, with and without a category")
    void should_returnSameCards_when_staticAndDynamicPathMatchTheSameRows() throws Exception {
        String first = "Лами об\u2019єм";
        String second = "Лами другі об\u2019єм";
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM platform_categories WHERE lower(display_name) LIKE '%лами%'", Integer.class))
                .as("no category label matches the word, so the salon side stays on the static path")
                .isZero();
        String third = "Лами і об\u2019єм";
        String fourth = "Лами яскраві об\u2019єм";
        UUID rich = null;
        String[] ratings = {"4.20", "4.90", "4.50", "4.70"};
        int[] prices = {700, 500, 900, 600};
        int[] reviews = {3, 1, 9, 5};
        for (int i = 0; i < 4; i++) {
            BigDecimal price = BigDecimal.valueOf(prices[i]);
            UUID master = seedNamedIndependentMaster("Київ", ratings[i], "Ірина", "Проста");
            seedNamedServiceForMaster(master, first, "HAIRCUT", price);
            seedNamedServiceForMaster(master, second, "MANICURE", price.add(BigDecimal.TEN));
            jdbcTemplate.update("UPDATE masters SET review_count = ? WHERE id = ?", reviews[i], master);
            UUID salon = seedNamedSalon("Київ", "Aura Corner " + i);
            jdbcTemplate.update("UPDATE salons SET avg_rating = ?::numeric, review_count = ? WHERE id = ?",
                    ratings[i], reviews[i], salon);
            UUID salonMaster = seedSalonMasterFor(salon, "Київ", ratings[i]);
            UUID firstDef = seedTypedSalonOwnedDef(salon, first, "HAIRCUT", "FIXED", price, null, null, true);
            linkMasterToOwnedDef(salonMaster, firstDef, null, true);
            linkMasterToOwnedDef(salonMaster, seedTypedSalonOwnedDef(salon, second, "MANICURE", "FIXED",
                    price.add(BigDecimal.TEN), null, null, true), null, true);
            if (i == 0) {
                rich = salon;
                UUID colleague = seedSalonMasterFor(salon, "Київ", ratings[i]);
                linkMasterToOwnedDef(colleague, firstDef, new BigDecimal("1500.00"), true);
                linkMasterToOwnedDef(colleague, seedTypedSalonOwnedDef(salon, third, "HAIRCUT", "FIXED",
                        price, null, null, true), null, true);
                linkMasterToOwnedDef(colleague, seedTypedSalonOwnedDef(salon, fourth, "MANICURE", "FIXED",
                        price, null, null, true), null, true);
                jdbcTemplate.update("UPDATE salons SET street = 'Хрещатик', building_no = '1' WHERE id = ?", salon);
                jdbcTemplate.update("INSERT INTO media_files (id, entity_type, entity_id, media_type, r2_key, "
                                + "r2_url, created_at, updated_at) VALUES (?, 'SALON', ?, 'PORTFOLIO', "
                                + "'test/rich.jpg', 'https://media.test/rich.jpg', NOW(), NOW())",
                        UUID.randomUUID(), salon);
            }
        }

        HttpHeaders client = signedInClient();

        for (String sort : java.util.List.of("RATING_DESC", "PRICE_ASC", "PRICE_DESC", "REVIEWS_DESC")) {
            for (String category : java.util.List.of("", "&category=HAIRCUT")) {
                java.util.List<String> masters = new java.util.ArrayList<>();
                java.util.List<String> salons = new java.util.ArrayList<>();
                for (int number = 0; number < 2; number++) {
                    String rest = category + "&sort=" + sort + "&page=" + number + "&size=2";
                    String label = rest.substring(1);
                    JsonNode plainSalons = signedSearch(SALONS_URL, "?q=" + enc("Лами") + rest, client);
                    JsonNode apostropheSalons = signedSearch(SALONS_URL, "?q=" + enc("об'єм") + rest, client);
                    JsonNode plainMasters = signedSearch(MASTERS_URL, "?q=" + enc("Лами") + rest, client);
                    JsonNode apostropheMasters = signedSearch(MASTERS_URL, "?q=" + enc("об'єм") + rest, client);

                    assertThat(apostropheSalons.path("data")).as(label).isEqualTo(plainSalons.path("data"));
                    assertThat(apostropheMasters.path("data")).as(label).isEqualTo(plainMasters.path("data"));
                    assertThat(apostropheSalons.path("totalElements").asInt()).as(label).isEqualTo(4)
                            .isEqualTo(plainSalons.path("totalElements").asInt());
                    assertThat(apostropheMasters.path("totalElements").asInt()).as(label).isEqualTo(4)
                            .isEqualTo(plainMasters.path("totalElements").asInt());
                    for (JsonNode page : java.util.List.of(plainSalons, plainMasters)) {
                        for (JsonNode row : page.path("data")) {
                            if (rich.toString().equals(row.path("salonId").asText())) {
                                assertThat(new BigDecimal(row.path("priceMax").asText())).as(label)
                                        .isGreaterThan(new BigDecimal(row.path("priceMin").asText()));
                                assertThat(row.path("street").asText()).as(label).isEqualTo("Хрещатик");
                                assertThat(row.path("photos").size()).as(label).isEqualTo(1);
                                assertThat(matchedServiceNames(row)).as(label)
                                        .hasSize(category.isEmpty() ? 3 : 2);
                            } else if (category.isEmpty()) {
                                assertThat(matchedServiceNames(row)).as(label)
                                        .containsExactlyInAnyOrder(first, second);
                            } else {
                                assertThat(matchedServiceNames(row)).as(label).containsExactly(first);
                            }
                        }
                    }
                    salons.addAll(salonIds(apostropheSalons));
                    masters.addAll(masterIds(apostropheMasters));
                }
                assertThat(salons).as(sort + category).hasSize(4).doesNotHaveDuplicates();
                assertThat(masters).as(sort + category).hasSize(4).doesNotHaveDuplicates();
            }
        }
    }

    @Test
    @DisplayName("SRCH-60: an apostrophe at the start or end of a word, two in one word, two words with one each; "
            + "apostrophes alone run no search")
    void should_matchEdgeApostrophes_when_typedInAnyForm() throws Exception {
        UUID master = seedNamedIndependentMaster("Київ", "4.90", "Мар\u2019яна", "Проста");
        seedNamedServiceForMaster(master, "Лами об\u02BCєм п\u2019ят\u2019ух", "HAIRCUT", new BigDecimal("500.00"));
        UUID salon = seedNamedSalon("Київ", "Мар\u02BCяна Studio");
        linkMasterToOwnedDef(seedSalonMasterFor(salon, "Київ", "4.00"),
                seedTypedSalonOwnedDef(salon, "Лами об\u2019єм п\u02BCят\u02BCух", "HAIRCUT", "FIXED",
                        new BigDecimal("500.00"), null, null, true), null, true);

        for (String q : java.util.List.of("об'", "'єм", "п'ят'ух", "п\u00B4ят\u00B4ух", "об'єм мар'яна",
                "об\u2018єм мар\u02BCяна")) {
            assertThat(masterIds(masterSearchRaw("?q=" + enc(q) + "&page=0&size=20"))).as(q)
                    .containsExactly(master.toString());
            assertThat(salonIds(salonSearchRaw("?q=" + enc(q) + "&page=0&size=20"))).as(q)
                    .containsExactly(salon.toString());
        }
        for (String q : java.util.List.of("'", "'".repeat(3))) {
            assertThat(masterIds(masterSearchRaw("?q=" + enc(q) + "&page=0&size=20"))).as(q).isEmpty();
            assertThat(salonIds(salonSearchRaw("?q=" + enc(q) + "&page=0&size=20"))).as(q).isEmpty();
        }
    }

    @Test
    @DisplayName("SRCH-60: a category label with an apostrophe finds its services, masters and salons")
    void should_matchCategoryLabel_when_labelHasApostrophe() throws Exception {
        String label = jdbcTemplate.queryForObject(
                "SELECT display_name FROM platform_categories WHERE name = 'INJECTION_COSMETOLOGY'", String.class);
        assertThat(label).contains("'");
        UUID master = seedNamedIndependentMaster("Київ", "4.90", "Ірина", "Проста");
        seedNamedServiceForMaster(master, "Біоревіталізація", "INJECTION_COSMETOLOGY", new BigDecimal("500.00"));
        UUID salon = seedNamedSalon("Київ", "Aura Corner");
        linkMasterToOwnedDef(seedSalonMasterFor(salon, "Київ", "4.00"),
                seedTypedSalonOwnedDef(salon, "Біоревіталізація", "INJECTION_COSMETOLOGY", "FIXED",
                        new BigDecimal("500.00"), null, null, true), null, true);
        String typed = label.split(" ")[0].replace('\'', '\u2019');

        JsonNode masters = masterSearchRaw("?q=" + enc(typed) + "&page=0&size=20");
        JsonNode salons = salonSearchRaw("?q=" + enc(typed) + "&page=0&size=20");

        assertThat(masterIds(masters)).containsExactly(master.toString());
        assertThat(matchedServiceNames(masters.path("data").get(0))).containsExactly("Біоревіталізація");
        assertThat(salonIds(salons)).containsExactly(salon.toString());
        assertThat(matchedServiceNames(salons.path("data").get(0))).containsExactly("Біоревіталізація");
    }

    // ── salon `q` + `serviceTypeSlugs` COMBINED (the dynamic salon path) ──────────
    //
    // No test combined the two before, so SalonSearchSql.dynamicQGroupPredicate,
    // .dynamicMatchedNamesPredicate and SearchService.appendSalonMatchedNamesLateral
    // executed in NO test at all — the exact path that previously drifted and
    // violated the locked "salon offering = master-performed only" rule (defect E).

    @Test
    @DisplayName("GET /search/salons?q=…&serviceTypeSlugs=… — the COMBINED filter ANDs both conditions (dynamic q group predicate)")
    void should_applyBothFilters_when_salonQCombinedWithServiceTypeSlugs() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID typeIdB = serviceTypeIdBySlug(SLUG_B);

        // Matches BOTH: bookable type-A service whose name carries the token.
        UUID both = seedActiveSalon("Київ", null);
        UUID bothDef = seedTypedSalonOwnedDef(both, "Кератин глибокий", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        linkMasterToOwnedDef(seedSalonMasterFor(both, "Київ", "4.00"), bothDef, null, true);

        // Right slug, WRONG name → excluded by q.
        UUID slugOnly = seedActiveSalon("Київ", null);
        UUID slugOnlyDef = seedTypedSalonOwnedDef(slugOnly, "Ботокс волосся", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        linkMasterToOwnedDef(seedSalonMasterFor(slugOnly, "Київ", "4.00"), slugOnlyDef, null, true);

        // Right name, WRONG slug → excluded by the service-type filter.
        UUID qOnly = seedActiveSalon("Київ", null);
        UUID qOnlyDef = seedTypedSalonOwnedDef(qOnly, "Кератин поверхневий", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdB, true);
        linkMasterToOwnedDef(seedSalonMasterFor(qOnly, "Київ", "4.00"), qOnlyDef, null, true);

        JsonNode data = salonSearchRaw(
                "?q=" + enc("Кератин") + "&serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");

        assertThat(salonIds(data))
                .as("the two filters are ANDed — a salon must satisfy the free text AND offer a "
                        + "bookable service of the selected type")
                .containsExactly(both.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/salons?q=… — an ORPHAN salon service (no active master performs it) must be invisible on BOTH the static (q-only) and dynamic (q + slug) paths")
    void should_hideOrphanSalonService_onBothStaticAndDynamicQPaths() throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);

        // Active SALON-owned definition with NO active master performing it — the
        // locked rule is that it is hidden EVERYWHERE, so it must never satisfy `q`.
        UUID orphanSalon = seedActiveSalon("Київ", null);
        seedSalonOwnedServiceNoMaster(orphanSalon, "Кератинсирота відновлення", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);

        // Control: the SAME service name, but genuinely bookable.
        UUID bookableSalon = seedActiveSalon("Київ", null);
        UUID bookableDef = seedTypedSalonOwnedDef(bookableSalon, "Кератинсирота глибокий", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        linkMasterToOwnedDef(seedSalonMasterFor(bookableSalon, "Київ", "4.00"), bookableDef, null, true);

        // Static path — `q` only (no slug filter → the repository projection queries).
        assertThat(salonIds(salonSearchRaw("?q=" + enc("Кератинсирота") + "&page=0&size=20")))
                .as("STATIC path: an orphan salon service must not make its salon findable by `q`")
                .containsExactly(bookableSalon.toString());

        // Dynamic path — `q` + slug (SearchService.buildSalonSearchSql).
        assertThat(salonIds(salonSearchRaw(
                "?q=" + enc("Кератинсирота") + "&serviceTypeSlugs=" + SLUG_A + "&page=0&size=20")))
                .as("DYNAMIC path (q + serviceTypeSlugs): the bookable-master gate must be present "
                        + "here too — this is the drift that violated the locked rule before")
                .containsExactly(bookableSalon.toString());
    }

    @Test
    @DisplayName("GET /search/salons?q=… (MULTI token) — tokens spread across TWO different bookable services of one salon must NOT match")
    void should_notMatchSalon_when_tokensAreSpreadAcrossTwoDifferentServices() throws Exception {

        UUID falsePositive = seedActiveSalon("Київ", null);
        UUID fpMaster = seedSalonMasterFor(falsePositive, "Київ", "4.00");
        UUID fpDefOne = seedTypedSalonOwnedDef(falsePositive, "Ботокс вій", "LASHES",
                "FIXED", new BigDecimal("300.00"), null, null, true);
        UUID fpDefTwo = seedTypedSalonOwnedDef(falsePositive, "Щастя для волосся", "HAIRCUT",
                "FIXED", new BigDecimal("400.00"), null, null, true);
        linkMasterToOwnedDef(fpMaster, fpDefOne, null, true);
        linkMasterToOwnedDef(fpMaster, fpDefTwo, null, true);

        UUID truePositive = seedActiveSalon("Київ", null);
        UUID tpDef = seedTypedSalonOwnedDef(truePositive, "Ботокс для волосся", "HAIRCUT",
                "FIXED", new BigDecimal("500.00"), null, null, true);
        linkMasterToOwnedDef(seedSalonMasterFor(truePositive, "Київ", "4.00"), tpDef, null, true);

        JsonNode data = salonSearchRaw("?q=" + enc("Ботокс для волосся") + "&page=0&size=20");

        assertThat(salonIds(data))
                .as("salon-side group scoping: all tokens must be carried by the salon name or by "
                        + "ONE single bookable service, never jointly by two")
                .containsExactly(truePositive.toString());
    }

    @Test
    @DisplayName("GET /search/salons?q=… — a mixed query (one token by SALON NAME, one by a bookable service) matches")
    void should_matchSalon_when_oneTokenByNameAndOneByService() throws Exception {

        UUID salonId = seedNamedSalon("Київ", "Aura Corner");
        UUID def = seedTypedSalonOwnedDef(salonId, "Манікюр гелевий", "MANICURE",
                "FIXED", new BigDecimal("300.00"), null, null, true);
        linkMasterToOwnedDef(seedSalonMasterFor(salonId, "Київ", "4.00"), def, null, true);

        // Decoy carrying the service token but not the name token.
        UUID decoy = seedNamedSalon("Київ", "Shine Bar");
        UUID decoyDef = seedTypedSalonOwnedDef(decoy, "Манікюр класичний", "MANICURE",
                "FIXED", new BigDecimal("300.00"), null, null, true);
        linkMasterToOwnedDef(seedSalonMasterFor(decoy, "Київ", "4.00"), decoyDef, null, true);

        JsonNode data = salonSearchRaw("?q=" + enc("Aura манікюр") + "&page=0&size=20");

        assertThat(salonIds(data))
                .as("the salon name is re-tested INSIDE the bookable-service EXISTS, which is what "
                        + "makes a mixed name+service query match (MULTI_TOKEN_GUARD is TRUE here)")
                .containsExactly(salonId.toString());
    }

    // ── matchedServiceNames[] for FREE TEXT ───────────────────────────────────────

    @Test
    @DisplayName("GET /search/masters?q=<service name> — matchedServiceNames names the service that EXPLAINS the match, for a single AND a multi token query")
    void should_populateMatchedServiceNames_when_masterQMatchesServiceName() throws Exception {

        UUID masterId = seedNamedIndependentMaster("Київ", "4.90", "Ірина", "Пояснена");
        seedNamedServiceForMaster(masterId, "Ботокс для волосся", "HAIRCUT", new BigDecimal("700.00"));
        seedNamedServiceForMaster(masterId, "Педикюр класичний", "PEDICURE", new BigDecimal("400.00"));

        assertThat(matchedServiceNames(
                masterSearchRaw("?q=" + enc("Ботокс") + "&page=0&size=20").path("data").get(0)))
                .as("single-token service match — only the service whose OWN name carries the "
                        + "token explains the row; the unrelated pedicure must not be listed")
                .containsExactly("Ботокс для волосся");

        assertThat(matchedServiceNames(
                masterSearchRaw("?q=" + enc("Ботокс волосся") + "&page=0&size=20").path("data").get(0)))
                .as("multi-token service match resolves to the same explaining service")
                .containsExactly("Ботокс для волосся");
    }

    @Test
    @DisplayName("GET /search/masters?q=<person name> — matchedServiceNames is EMPTY for a pure NAME match (a service must contribute >=1 token through its own name)")
    void should_leaveMatchedServiceNamesEmpty_when_masterQMatchesNameOnly() throws Exception {

        UUID masterId = seedNamedIndependentMaster("Київ", "4.90", "Вікторія", "Руденко");
        seedNamedServiceForMaster(masterId, "Ботокс для волосся", "HAIRCUT", new BigDecimal("700.00"));
        seedNamedServiceForMaster(masterId, "Педикюр класичний", "PEDICURE", new BigDecimal("400.00"));

        JsonNode row = masterSearchRaw("?q=" + enc("Вікторія Руденко") + "&page=0&size=20")
                .path("data").get(0);

        assertThat(row.path("masterId").asText()).isEqualTo(masterId.toString());
        assertThat(matchedServiceNames(row))
                .as("a pure name match is explained by the NAME, not by services — every service "
                        + "trivially satisfies the group condition, so without the own-name "
                        + "contribution rule the card would list an alphabetical catalogue slice")
                .isEmpty();
        assertThat(row.path("serviceNames").size())
                .as("the card still falls back to the serviceNames preview")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("GET /search/masters?q=…&serviceTypeSlugs=… — matchedServiceNames is the INTERSECTION of both filters, and EMPTY when the intersection is empty")
    void should_intersectMatchedServiceNames_when_masterQCombinedWithServiceTypeSlugs()
            throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID typeIdB = serviceTypeIdBySlug(SLUG_B);

        UUID masterId = seedNamedIndependentMaster("Київ", "4.90", "Ірина", "Перетин");
        // Carries the q token AND the selected slug → in the intersection.
        seedTypedServiceForMaster(masterId, "Кератин відновлення", "HAIRCUT",
                new BigDecimal("500.00"), typeIdA, true, true);
        // Carries the q token but the OTHER slug → outside the intersection.
        seedTypedServiceForMaster(masterId, "Кератин догляд", "HAIRCUT",
                new BigDecimal("600.00"), typeIdB, true, true);

        assertThat(matchedServiceNames(masterSearchRaw(
                "?q=" + enc("Кератин") + "&serviceTypeSlugs=" + SLUG_A + "&page=0&size=20")
                .path("data").get(0)))
                .as("both filters are ANDed in the WHERE clause, so only services in the "
                        + "INTERSECTION explain the row — surfacing a union would show a service "
                        + "the user did not ask for")
                .containsExactly("Кератин відновлення");

        // Empty intersection: q is satisfied through the type-B service, the slug
        // through the type-A service, so the master matches but nothing explains it
        // under EVERY active filter.
        JsonNode disjoint = masterSearchRaw(
                "?q=" + enc("догляд") + "&serviceTypeSlugs=" + SLUG_A + "&page=0&size=20");
        assertThat(masterIds(disjoint))
                .as("the master still matches — the two WHERE filters are independent EXISTS")
                .containsExactly(masterId.toString());
        assertThat(matchedServiceNames(disjoint.path("data").get(0)))
                .as("empty intersection falls back to the serviceNames preview")
                .isEmpty();
    }

    @Test
    @DisplayName("GET /search/masters?q=… — matchedServiceNames is capped at 3 and deterministically ordered")
    void should_capMatchedServiceNamesAtThree_when_masterQMatchesManyServices() throws Exception {

        UUID masterId = seedNamedIndependentMaster("Київ", "4.90", "Ірина", "Багата");
        seedNamedServiceForMaster(masterId, "Догляд Альфа", "HAIRCUT", new BigDecimal("300.00"));
        seedNamedServiceForMaster(masterId, "Догляд Бета", "HAIRCUT", new BigDecimal("400.00"));
        seedNamedServiceForMaster(masterId, "Догляд Гамма", "HAIRCUT", new BigDecimal("500.00"));
        seedNamedServiceForMaster(masterId, "Догляд Дельта", "HAIRCUT", new BigDecimal("600.00"));

        assertThat(matchedServiceNames(
                masterSearchRaw("?q=" + enc("Догляд") + "&page=0&size=20").path("data").get(0)))
                .as("four services carry the token; the field is capped at SERVICE_NAME_CAP=3 and "
                        + "sorted, so the page is deterministic across requests")
                .containsExactly("Догляд Альфа", "Догляд Бета", "Догляд Гамма");
    }

    @Test
    @DisplayName("GET /search/salons?q=<service name> — matchedServiceNames names the explaining bookable service (static path), and is EMPTY for a pure salon-name match")
    void should_populateSalonMatchedServiceNames_when_qMatchesServiceName() throws Exception {

        UUID salonId = seedNamedSalon("Київ", "Aura Corner");
        UUID master = seedSalonMasterFor(salonId, "Київ", "4.00");
        UUID keratin = seedTypedSalonOwnedDef(salonId, "Кератин глибокий", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, null, true);
        UUID manicure = seedTypedSalonOwnedDef(salonId, "Манікюр гелевий", "MANICURE",
                "FIXED", new BigDecimal("400.00"), null, null, true);
        linkMasterToOwnedDef(master, keratin, null, true);
        linkMasterToOwnedDef(master, manicure, null, true);

        assertThat(matchedServiceNames(
                salonSearchRaw("?q=" + enc("Кератин") + "&page=0&size=20").path("data").get(0)))
                .as("only the bookable service whose OWN name carries the token explains the row")
                .containsExactly("Кератин глибокий");

        assertThat(matchedServiceNames(
                salonSearchRaw("?q=" + enc("Aura") + "&page=0&size=20").path("data").get(0)))
                .as("a pure salon-NAME match is explained by the name — matchedServiceNames stays "
                        + "empty and the card falls back to serviceNames")
                .isEmpty();
    }

    @Test
    @DisplayName("GET /search/salons?q=…&serviceTypeSlugs=… — matchedServiceNames on the DYNAMIC path is the intersection of free text and slug")
    void should_intersectSalonMatchedServiceNames_when_qCombinedWithServiceTypeSlugs()
            throws Exception {
        UUID typeIdA = serviceTypeIdBySlug(SLUG_A);
        UUID typeIdB = serviceTypeIdBySlug(SLUG_B);

        UUID salonId = seedNamedSalon("Київ", "Aura Corner");
        UUID master = seedSalonMasterFor(salonId, "Київ", "4.00");
        UUID inBoth = seedTypedSalonOwnedDef(salonId, "Кератин відновлення", "HAIRCUT",
                "FIXED", new BigDecimal("300.00"), null, typeIdA, true);
        UUID qOnly = seedTypedSalonOwnedDef(salonId, "Кератин догляд", "HAIRCUT",
                "FIXED", new BigDecimal("400.00"), null, typeIdB, true);
        linkMasterToOwnedDef(master, inBoth, null, true);
        linkMasterToOwnedDef(master, qOnly, null, true);

        assertThat(matchedServiceNames(salonSearchRaw(
                "?q=" + enc("Кератин") + "&serviceTypeSlugs=" + SLUG_A + "&page=0&size=20")
                .path("data").get(0)))
                .as("dynamicMatchedNamesPredicate ANDed with the slug disjunction — the type-B "
                        + "service carries the token but is not in the selected type")
                .containsExactly("Кератин відновлення");
    }

    // ── :sortMode ordering across TWO pages (paging disjointness + NULLS LAST) ────
    //
    // Every pre-existing ordering test fetched page=0&size=20 only, so a broken
    // inner/outer ORDER BY pair that returns the RIGHT rows in the WRONG order — or
    // the same row on both pages — would have passed. These fetch two pages.

    @Test
    @DisplayName("GET /search/masters — two pages under each sort mode are DISJOINT and globally ordered (inner Top-N and outer ORDER BY agree)")
    void should_returnDisjointOrderedPages_when_pagingUnderEachSortMode() throws Exception {
        UUID cityId = majorCityIdByName("Київ");

        // Five masters, each with a DISTINCT avg_rating, review_count and price, so
        // every sort mode has a total order with no ties to mask a paging defect.
        record Fixture(String rating, int reviews, String price) {}
        java.util.List<Fixture> fixtures = java.util.List.of(
                new Fixture("4.90", 50, "100.00"),
                new Fixture("4.70", 40, "200.00"),
                new Fixture("4.50", 30, "300.00"),
                new Fixture("4.30", 20, "400.00"),
                new Fixture("4.10", 10, "500.00"));
        for (Fixture fixture : fixtures) {
            UUID masterId = seedMasterWithReviewCount("Київ", fixture.rating(), fixture.reviews());
            seedServiceWithCategory(masterId, masterId, "HAIRCUT",
                    new BigDecimal(fixture.price()), true, true);
        }

        for (String sort : java.util.List.of("RATING_DESC", "PRICE_ASC", "PRICE_DESC", "REVIEWS_DESC")) {
            String base = "?location.cityId=" + cityId + "&sort=" + sort + "&size=2&page=";
            java.util.List<String> first = masterIds(masterSearch(base + "0"));
            java.util.List<String> second = masterIds(masterSearch(base + "1"));
            java.util.List<String> whole = masterIds(
                    masterSearch("?location.cityId=" + cityId + "&sort=" + sort + "&size=20&page=0"));

            assertThat(first).as("sort=%s page 0 is a full page", sort).hasSize(2);
            assertThat(second).as("sort=%s page 1 is a full page", sort).hasSize(2);
            assertThat(first)
                    .as("sort=%s — page 0 and page 1 must share NO row; a row on both pages means "
                            + "the inner Top-N ordering is unstable or disagrees with the outer one", sort)
                    .doesNotContainAnyElementsOf(second);
            assertThat(new java.util.ArrayList<>(first) {{ addAll(second); }})
                    .as("sort=%s — the two pages concatenated must equal the first four rows of the "
                            + "single-page ordering (ordering is stable across paging)", sort)
                    .isEqualTo(whole.subList(0, 4));
        }
    }

    @Test
    @DisplayName("GET /search/masters?sort=PRICE_DESC — an unpriced master sorts LAST (explicit NULLS LAST), not first")
    void should_sortUnpricedMasterLast_when_priceDescOrdering() throws Exception {
        UUID cityId = majorCityIdByName("Київ");

        UUID priced = seedMaster("Київ", "4.50");
        seedServiceWithCategory(priced, priced, "HAIRCUT", new BigDecimal("300.00"), true, true);
        // Discoverable (one owned active service + hours) but unpriced: the JDBC-seeded service
        // never refreshes the denormalised min_effective_price, so it stays NULL. (A master with no
        // service at all is no longer listed — bookability, 2026-10-05.)
        UUID unpriced = seedMasterWithCity("Київ", "4.90");

        assertThat(masterIds(masterSearch(
                "?location.cityId=" + cityId + "&sort=PRICE_DESC&page=0&size=20")))
                .as("PRICE_DESC carries an explicit NULLS LAST — without it Postgres sorts NULLs "
                        + "FIRST on a DESC ordering and every unpriced master would head the grid")
                .containsExactly(priced.toString(), unpriced.toString());

        assertThat(masterIds(masterSearch(
                "?location.cityId=" + cityId + "&sort=PRICE_ASC&page=0&size=20")))
                .as("PRICE_ASC keeps the unpriced master last too")
                .containsExactly(priced.toString(), unpriced.toString());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /**
     * Seeds an INDEPENDENT_MASTER-owned {@code service_definitions} row and returns
     * its id, with <b>NO {@code master_services} row</b> — so a DIFFERENT master can
     * be cross-linked to it via {@link #linkMasterToOwnedDef}.
     *
     * <p>Every other service seeder in this class writes {@code owner_id == masterId}
     * and links that same master, which is why no other fixture can build the
     * owner/assignment MISMATCH that {@code appendMasterOwnedServiceGate} exists to
     * reject. This one exists purely to build it: the definition is owned by
     * {@code ownerMasterId} while the caller links some other master to it.</p>
     */
    private UUID seedIndependentOwnedDefNoLink(UUID ownerMasterId, String serviceName,
                                               String category, BigDecimal basePrice) {
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions " +
                        "(id, owner_type, owner_id, name, category, service_type_id, base_duration_minutes, base_price, buffer_minutes_after, is_active, created_at, updated_at) " +
                        "VALUES (?, 'INDEPENDENT_MASTER', ?, ?, ?, ?, 60, ?, 0, true, NOW(), NOW())",
                serviceDefId, ownerMasterId, serviceName, category,
                unrelatedServiceTypeId(), basePrice);
        return serviceDefId;
    }

    /**
     * Issues an anonymous master search against an ALREADY-ENCODED query string,
     * bypassing {@link TestRestTemplate}'s URI-template expansion.
     *
     * <p>Required for every multi-token {@code ?q=} test: a literal space in a URI
     * template is not encoded the same way across Spring versions, and a
     * pre-encoded {@code %20} would be re-encoded to {@code %2520}. Same reasoning
     * as {@link #rawUri} for the literal-{@code %} tests.</p>
     */
    private JsonNode masterSearchRaw(String encodedQuery) throws Exception {
        ResponseEntity<String> response = restTemplate.exchange(
                rawUri(MASTERS_URL + encodedQuery), HttpMethod.GET, anonymous(), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(response.getBody()).path("data");
    }

    /** Salon counterpart of {@link #masterSearchRaw}. */
    private JsonNode salonSearchRaw(String encodedQuery) throws Exception {
        ResponseEntity<String> response = restTemplate.exchange(
                rawUri(SALONS_URL + encodedQuery), HttpMethod.GET, anonymous(), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(response.getBody()).path("data");
    }

    // ── free-text search by CATEGORY DISPLAY NAME ────────────────────────────
    //
    // «Нарощення вій» is a platform_categories.display_name (V74 seed,
    // name = LASH_EXTENSIONS, active). It appears in NO service_definitions.name and
    // NO service_types.name_uk, and the free-text predicate reached neither
    // platform_categories nor any category column — so typing the name of the
    // category you are shopping for, the single most natural query there is,
    // returned zero rows while hundreds of masters offered exactly that category.
    //
    // These are end-to-end guards over the WHOLE stack (resolver → cached label list
    // → generated SQL → Postgres), which is the only level at which the fix can be
    // proven: SearchServiceTest can only assert the SQL text.

    /** {@code LASH_EXTENSIONS} — display name «Нарощення вій» (V74 seed, active). */
    private static final String LASH_EXTENSIONS_CATEGORY = "LASH_EXTENSIONS";
    /** The literal a client types. Deliberately NOT any seeded service name. */
    private static final String LASH_EXTENSIONS_LABEL = "Нарощення вій";

    @Test
    @DisplayName("GET /search/masters?q=«Нарощення вій» — a CATEGORY display name matches masters offering that category, even though no service NAME contains either token")
    void should_findMastersByCategoryDisplayName_when_qIsACategoryLabel() throws Exception {

        // The service NAME shares no token with the query — the ONLY thing linking
        // this master to «Нарощення вій» is service_definitions.category. Before the
        // fix this search returned nothing at all.
        UUID lashMaster = seedNamedIndependentMaster("Київ", "4.90", "Оксана", "Литвин");
        seedNamedServiceForMaster(lashMaster, "Класика 2Д", LASH_EXTENSIONS_CATEGORY,
                new BigDecimal("600.00"));

        // Decoy in a different category, so an empty/total assertion cannot pass
        // vacuously and a "match everything" regression would be caught.
        UUID otherMaster = seedNamedIndependentMaster("Київ", "4.80", "Олена", "Ковач");
        seedNamedServiceForMaster(otherMaster, "Манікюр класичний", "MANICURE",
                new BigDecimal("400.00"));

        JsonNode data = masterSearchRaw("?q=" + enc(LASH_EXTENSIONS_LABEL) + "&page=0&size=20");

        assertThat(masterIds(data))
                .as("the category display name resolves to LASH_EXTENSIONS and matches by category")
                .containsExactly(lashMaster.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("GET /search/masters?q=«Нарощення вій» — the free-text result set EQUALS the category-filter result set (the correctness target)")
    void should_matchCategoryFilterResultSet_when_qIsACategoryLabel() throws Exception {

        UUID lashOne = seedNamedIndependentMaster("Київ", "4.90", "Оксана", "Литвин");
        seedNamedServiceForMaster(lashOne, "Класика 2Д", LASH_EXTENSIONS_CATEGORY, new BigDecimal("600.00"));
        UUID lashTwo = seedNamedIndependentMaster("Київ", "4.10", "Ірина", "Гнатюк");
        seedNamedServiceForMaster(lashTwo, "Об'єм 3Д", LASH_EXTENSIONS_CATEGORY, new BigDecimal("800.00"));
        UUID decoy = seedNamedIndependentMaster("Київ", "4.80", "Олена", "Ковач");
        seedNamedServiceForMaster(decoy, "Манікюр класичний", "MANICURE", new BigDecimal("400.00"));

        java.util.List<String> byFreeText = masterIds(
                masterSearchRaw("?q=" + enc(LASH_EXTENSIONS_LABEL) + "&page=0&size=20"));
        java.util.List<String> byCategoryFilter = masterIds(
                masterSearchRaw("?category=" + LASH_EXTENSIONS_CATEGORY + "&page=0&size=20"));

        assertThat(byFreeText)
                .as("typing the category label must reach exactly the providers the explicit "
                        + "category facet reaches — anything less is the bug, anything more is a leak")
                .containsExactlyInAnyOrderElementsOf(byCategoryFilter)
                .containsExactlyInAnyOrder(lashOne.toString(), lashTwo.toString());
    }

    @Test
    @DisplayName("GET /search/masters?q=«Нарощення вій» — matchedServiceNames EXPLAINS the category match instead of falling back to an arbitrary catalogue slice")
    void should_explainCategoryMatch_inMatchedServiceNames_when_qIsACategoryLabel() throws Exception {

        // A multi-category master: without the category half of the matched-names
        // lateral, condition (b) ("contributes a token through its own name") rejects
        // every service here, matchedServiceNames comes back empty, and the card falls
        // back to a whole-catalogue preview that can show the MANICURE service.
        UUID master = seedNamedIndependentMaster("Київ", "4.90", "Оксана", "Литвин");
        seedNamedServiceForMaster(master, "Класика 2Д", LASH_EXTENSIONS_CATEGORY, new BigDecimal("600.00"));
        seedNamedServiceForMaster(master, "Манікюр класичний", "MANICURE", new BigDecimal("400.00"));

        JsonNode row = masterSearchRaw("?q=" + enc(LASH_EXTENSIONS_LABEL) + "&page=0&size=20")
                .path("data").get(0);

        assertThat(matchedServiceNames(row))
                .as("only the services in the matched category explain the match")
                .containsExactly("Класика 2Д");
    }

    @Test
    @DisplayName("GET /search/masters?q=«Нарощення вій» — an INACTIVE master_services assignment must NOT make the master discoverable by category (the active gate is not bypassed)")
    void should_notDiscoverMasterByCategory_when_theAssignmentIsInactive() throws Exception {

        // The category disjunct sits INSIDE the correlated EXISTS over active
        // assignments. If it were ever lifted to the master level, this master would
        // surface for a category they no longer offer.
        UUID master = seedNamedIndependentMaster("Київ", "4.90", "Оксана", "Литвин");
        seedTypedServiceForMaster(master, "Класика 2Д", LASH_EXTENSIONS_CATEGORY,
                new BigDecimal("600.00"), null, true, false);

        // Control: an identical master with an ACTIVE assignment IS found, so the
        // empty result below is the active gate and not an unsearchable fixture.
        UUID control = seedNamedIndependentMaster("Київ", "4.50", "Ірина", "Гнатюк");
        seedNamedServiceForMaster(control, "Класика 3Д", LASH_EXTENSIONS_CATEGORY,
                new BigDecimal("700.00"));

        JsonNode data = masterSearchRaw("?q=" + enc(LASH_EXTENSIONS_LABEL) + "&page=0&size=20");

        assertThat(masterIds(data))
                .as("a category match still requires an ACTIVE assignment to an ACTIVE definition")
                .containsExactly(control.toString());
    }

    @Test
    @DisplayName("GET /search/masters?q=«Педикюр» — a SOFT-DISABLED category label must NOT resolve (only selectable categories participate)")
    void should_notResolveCategory_when_theCategoryIsInactive() throws Exception {

        // PEDICURE is soft-disabled by V74 (active = FALSE) while its display name
        // «Педикюр» survives. It must not widen the search, or a category an admin
        // deliberately retired would quietly come back to life through the search box.
        UUID hidden = seedNamedIndependentMaster("Київ", "4.90", "Оксана", "Литвин");
        seedNamedServiceForMaster(hidden, "Догляд за стопами", "PEDICURE", new BigDecimal("500.00"));
        UUID byName = seedNamedIndependentMaster("Київ", "4.50", "Ірина", "Гнатюк");
        seedNamedServiceForMaster(byName, "Педикюр класичний", "PEDICURE", new BigDecimal("450.00"));

        JsonNode data = masterSearchRaw("?q=" + enc("Педикюр") + "&page=0&size=20");

        assertThat(masterIds(data))
                .as("only the master whose SERVICE NAME contains the token matches — the disabled "
                        + "category label resolves to nothing")
                .containsExactly(byName.toString());
    }

    @Test
    @DisplayName("GET /search/salons?q=«Нарощення вій» — the category label matches salons, and an ORPHAN service in that category stays invisible (salon offering = master-performed only)")
    void should_findSalonsByCategoryDisplayName_andKeepOrphanServicesHidden() throws Exception {

        // Bookable: an ACTIVE master of THIS salon performs the LASH_EXTENSIONS service.
        UUID bookableSalon = seedActiveSalon("Київ", null);
        UUID bookableMaster = seedSalonMasterFor(bookableSalon, "Київ", "4.60");
        seedNamedSalonServiceForMaster(bookableMaster, bookableSalon, "Класика 2Д",
                LASH_EXTENSIONS_CATEGORY, new BigDecimal("600.00"));

        // Orphan: the SAME category, but no active master performs it. The locked rule
        // is that it is hidden everywhere — the category disjunct must not route around
        // the bookable-master gate it is nested inside.
        UUID orphanSalon = seedActiveSalon("Київ", null);
        seedSalonOwnedServiceNoMaster(orphanSalon, "Об'єм 3Д", LASH_EXTENSIONS_CATEGORY,
                "FIXED", new BigDecimal("800.00"), null, null, true);

        JsonNode data = salonSearchRaw("?q=" + enc(LASH_EXTENSIONS_LABEL) + "&page=0&size=20");

        assertThat(salonIds(data))
                .as("the category label finds the bookable salon; the orphan salon service must "
                        + "not make its salon discoverable by category any more than by name")
                .containsExactly(bookableSalon.toString());
        assertThat(data.path("totalElements").asLong()).isEqualTo(1L);
    }

    /** Reads the {@code matchedServiceNames} array of a single search result row. */
    private static java.util.List<String> matchedServiceNames(JsonNode row) {
        java.util.List<String> names = new java.util.ArrayList<>();
        row.path("matchedServiceNames").forEach(n -> names.add(n.asText()));
        return names;
    }

    /**
     * Seeds a SALON-owned {@code service_definitions} row (FIXED or RANGE) and
     * returns its id, with <b>NO {@code master_services} row</b> — the caller
     * attaches performing masters via {@link #linkMasterToOwnedDef}. Backs the
     * TARGET (bookable-gate) salon tests, which must control the master assignment
     * (present / inactive-link / inactive-master) and per-master
     * {@code price_override} independently of the owned def. Honours the V67
     * {@code chk_service_def_price_mode} CHECK: FIXED → {@code price_max} NULL;
     * RANGE → {@code price_max} >= {@code base_price}.
     */
    private UUID seedTypedSalonOwnedDef(UUID salonId, String serviceName, String category,
                                        String priceType, BigDecimal basePrice, BigDecimal priceMax,
                                        UUID serviceTypeId, boolean defActive) {
        UUID typeId = serviceTypeId != null ? serviceTypeId : unrelatedServiceTypeId();
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions " +
                        "(id, owner_type, owner_id, name, category, service_type_id, base_duration_minutes, base_price, price_type, price_max, buffer_minutes_after, is_active, created_at, updated_at) " +
                        "VALUES (?, 'SALON', ?, ?, ?, ?, 60, ?, ?, ?, 0, ?, NOW(), NOW())",
                serviceDefId, salonId, serviceName, category, typeId,
                basePrice, priceType, priceMax, defActive);
        return serviceDefId;
    }

    /**
     * Links an existing master to an existing {@code service_definitions} row via
     * a {@code master_services} row, with an optional per-master
     * {@code price_override} ({@code null} → the def's base_price is the effective
     * price) and a controllable {@code is_active} flag. Two DIFFERENT masters may
     * link to the same def (the UNIQUE key is on {@code (master_id, service_def_id)}).
     * Backs the TARGET salon price-band tests where performing masters' effective
     * prices diverge from the salon-owned base_price.
     */
    private void linkMasterToOwnedDef(UUID masterId, UUID serviceDefId,
                                      BigDecimal priceOverride, boolean msActive) {
        // Phase 311 V165's chk_master_service_price_mode forbids a partial band: a non-null
        // price_override now REQUIRES price_type_override alongside it. Every caller of this
        // helper that passes an override means "this master fixed their own single price" (the
        // pre-311 semantic — search's price-band tests only ever assert on the resulting floor),
        // so FIXED is set here whenever priceOverride is non-null; a null override stays fully
        // Inherited (both columns NULL), unchanged.
        String priceTypeOverride = priceOverride != null ? "FIXED" : null;
        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, price_override, " +
                        "price_type_override, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, NOW(), NOW())",
                UUID.randomUUID(), masterId, serviceDefId, priceOverride, priceTypeOverride, msActive);
    }

    /**
     * Seeds an ACTIVE-or-inactive SALON-owned {@code service_definitions} row
     * (FIXED or RANGE) created directly under the salon's catalog — exactly as
     * {@code POST /salons/{id}/services} does — with <b>NO {@code master_services}
     * row at all</b>. This is the production shape that the pre-fix
     * master_services-join salon search could never see; it is the row-source
     * the fix pins. Distinct from {@link #seedSalonServiceForMaster} /
     * {@link #seedTypedSalonServiceForMaster}, which always attach a master link.
     *
     * <p>Honours the V67 {@code chk_service_def_price_mode} CHECK: FIXED →
     * {@code price_max} NULL; RANGE → {@code price_max} >= {@code base_price}.</p>
     *
     * @param serviceTypeId platform service-type FK. A {@code null} is substituted
     *                      with an {@link #unrelatedServiceTypeId() unrelated seeded
     *                      type} (V111 made the FK mandatory) so the category-only /
     *                      legacy row stays a FK-only NON-match for any asserted slug.
     */
    private void seedSalonOwnedServiceNoMaster(UUID salonId, String serviceName, String category,
                                               String priceType, BigDecimal basePrice,
                                               BigDecimal priceMax, UUID serviceTypeId,
                                               boolean defActive) {
        UUID typeId = serviceTypeId != null ? serviceTypeId : unrelatedServiceTypeId();
        jdbcTemplate.update(
                "INSERT INTO service_definitions " +
                        "(id, owner_type, owner_id, name, category, service_type_id, base_duration_minutes, base_price, price_type, price_max, buffer_minutes_after, is_active, created_at, updated_at) " +
                        "VALUES (?, 'SALON', ?, ?, ?, ?, 60, ?, ?, ?, 0, ?, NOW(), NOW())",
                UUID.randomUUID(), salonId, serviceName, category, typeId,
                basePrice, priceType, priceMax, defActive);
        // Deliberately NO master_services INSERT — that absence is the test fixture.
    }

    /** Issues an anonymous master search and returns the {@code data} (PageResponse) node. */
    private JsonNode masterSearch(String query) throws Exception {
        ResponseEntity<String> response = restTemplate.exchange(
                MASTERS_URL + query, HttpMethod.GET, anonymous(), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(response.getBody()).path("data");
    }

    /** Issues an anonymous salon search and returns the {@code data} (PageResponse) node. */
    private JsonNode salonSearch(String query) throws Exception {
        ResponseEntity<String> response = restTemplate.exchange(
                SALONS_URL + query, HttpMethod.GET, anonymous(), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(response.getBody()).path("data");
    }

    /** Collects the {@code masterId} strings of a search PageResponse data node. */
    private static java.util.List<String> masterIds(JsonNode data) {
        java.util.List<String> ids = new java.util.ArrayList<>();
        data.path("data").forEach(row -> ids.add(row.path("masterId").asText()));
        return ids;
    }

    /** Collects the {@code salonId} strings of a search PageResponse data node. */
    private static java.util.List<String> salonIds(JsonNode data) {
        java.util.List<String> ids = new java.util.ArrayList<>();
        data.path("data").forEach(row -> ids.add(row.path("salonId").asText()));
        return ids;
    }

    /** Resolves a Flyway-seeded {@code service_types.id} by its globally-unique slug. */
    private UUID serviceTypeIdBySlug(String slug) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM service_types WHERE slug = ?", UUID.class, slug);
    }

    /**
     * Per-test-instance cursor over {@link #unrelatedServiceTypeId()}'s allocation
     * pool. {@code null} until the first allocation (lazy — {@code jdbcTemplate} is
     * field-injected by Spring AFTER construction, so the pool cannot be built in a
     * field initializer). A plain instance field, not {@code static}: JUnit 5
     * constructs a fresh test instance per {@code @Test} method, so the cursor (and
     * therefore the "already allocated" set) resets naturally between tests without
     * leaking allocations across the suite.
     */
    private java.util.List<UUID> unrelatedServiceTypeIdPool;
    private int unrelatedServiceTypeIdCursor = 0;

    /**
     * Allocates the NEXT distinct, unused Flyway-seeded {@code service_type_id} out
     * of a deterministically-ordered pool — NEVER one of the slugs this suite
     * asserts on as a search predicate ({@code SLUG_A}, {@code SLUG_B},
     * {@code SLUG_SEARCH}) or the dedicated substring-collision trap
     * ({@code SLUG_SUBSTRING_SIBLING}, which several fixtures seed and assert
     * against explicitly by name).
     *
     * <p>Since V111 made {@code service_definitions.service_type_id} mandatory
     * (NOT NULL), fixture rows can no longer carry a NULL FK, so every helper that
     * doesn't receive an explicit {@code serviceTypeId} substitutes a call to this
     * method. It used to return ONE fixed type (the {@code beard-correction} slug)
     * for every call. That broke once V121 added a partial UNIQUE index on
     * {@code service_definitions(owner_type, owner_id, service_type_id) WHERE
     * is_active = true} (since V233: {@code ux_service_def_owner_type_duration_name_active},
     * which also keys on base duration + {@code lower(btrim(name))}) enforcing the product rule "reject duplicate active service
     * per owner and type" (commit 274f15e). Any fixture seeding TWO OR MORE active,
     * null-typed service_definitions for the SAME owner — a common shape for "an
     * owner has several distinct services" tests — collided on that single shared
     * filler type and threw {@code DuplicateKeyException}. Handing out a fresh,
     * never-repeated type per call keeps every such fixture's owner-scoped type set
     * collision-free while preserving the original "FK-only guaranteed NON-match"
     * property for every excluded slug.
     *
     * <p>Deterministic {@code ORDER BY slug} keeps allocation order — and therefore
     * test runs — reproducible; no {@code gen_random_uuid()} / random pick. The
     * ~140-row Flyway-seeded {@code service_types} table comfortably covers this
     * suite's per-test fixture counts; exhaustion throws rather than silently
     * wrapping back onto an already-used (and therefore colliding) type.
     */
    private UUID unrelatedServiceTypeId() {
        if (unrelatedServiceTypeIdPool == null) {
            unrelatedServiceTypeIdPool = jdbcTemplate.queryForList(
                    "SELECT id FROM service_types WHERE slug NOT IN (?, ?, ?, ?) ORDER BY slug",
                    UUID.class, SLUG_A, SLUG_B, SLUG_SEARCH, SLUG_SUBSTRING_SIBLING);
        }
        if (unrelatedServiceTypeIdCursor >= unrelatedServiceTypeIdPool.size()) {
            throw new IllegalStateException(
                    "unrelatedServiceTypeId() pool exhausted (" + unrelatedServiceTypeIdPool.size()
                            + " candidates) — this test seeds more distinct null-typed service_definitions "
                            + "for a single owner than the Flyway-seeded service_types supply can cover");
        }
        return unrelatedServiceTypeIdPool.get(unrelatedServiceTypeIdCursor++);
    }

    /**
     * Per-test-instance cursor over Flyway-seeded {@code service_types.slug}
     * values, excluding the four named constants (SLUG_A, SLUG_B, SLUG_SEARCH,
     * SLUG_SUBSTRING_SIBLING) so it never repeats one already spoken for by name.
     * Backs {@link #nextSearchableSlug()}.
     */
    private java.util.List<String> searchableSlugPool;
    private int searchableSlugCursor = 0;

    /**
     * Allocates the NEXT distinct, unused Flyway-seeded service-type slug for
     * fixtures that need an ADDITIONAL genuinely-SEARCHABLE slug beyond the named
     * constants — i.e. a slug meant to be passed as a real {@code ?serviceTypeSlugs=}
     * filter value, not excluded from search like {@link #unrelatedServiceTypeId()}.
     *
     * <p><b>Deliberately a SEPARATE pool from {@link #unrelatedServiceTypeId()}:</b>
     * that allocator's entire contract is "NEVER used as a search predicate" (a
     * guaranteed FK-only non-match for SLUG_A/B/SEARCH). This one is the opposite —
     * every slug it returns is meant to be searched on. Do not merge the two or
     * share a cursor between them; doing so would silently break
     * {@code unrelatedServiceTypeId()}'s non-match guarantee the moment a test
     * happened to also filter on an id this pool had handed out.
     *
     * <p>Added for the V121 rewrite of the four "two+ active defs sharing one
     * service_type_id for a single owner" fixtures (V121's index, commit 274f15e — since V233
     * {@code ux_service_def_owner_type_duration_name_active}): each needed
     * a domain-legal way to produce several DISTINCT-typed active services that
     * still all match a single combined filter, exploiting the OR/union semantics
     * of {@code serviceTypeSlugs} (a provider matches if it offers ANY selected
     * type — see {@link #should_returnMastersOfferingAnySlug_when_unionOfTwoSlugs()}
     * / {@link #should_returnSalonsOfferingAnySlug_when_unionOfTwoSlugs()}).
     * Deterministic {@code ORDER BY slug}; per-test-instance field, resets
     * naturally per JUnit 5's one-instance-per-{@code @Test}-method lifecycle.
     */
    private String nextSearchableSlug() {
        if (searchableSlugPool == null) {
            searchableSlugPool = jdbcTemplate.queryForList(
                    "SELECT slug FROM service_types WHERE slug NOT IN (?, ?, ?, ?) ORDER BY slug",
                    String.class, SLUG_A, SLUG_B, SLUG_SEARCH, SLUG_SUBSTRING_SIBLING);
        }
        if (searchableSlugCursor >= searchableSlugPool.size()) {
            throw new IllegalStateException(
                    "nextSearchableSlug() pool exhausted (" + searchableSlugPool.size() + " candidates)");
        }
        return searchableSlugPool.get(searchableSlugCursor++);
    }

    /**
     * Seeds an active (or inactive) INDEPENDENT_MASTER-owned service definition
     * with a controllable {@code service_type_id} plus a {@code master_services}
     * link, then
     * refreshes {@code masters.min_effective_price} so per-service + price
     * composition tests see the pre-computed column.
     *
     * <p>A {@code null} {@code serviceTypeId} is substituted with an
     * {@link #unrelatedServiceTypeId() unrelated seeded type} (V111 made the FK
     * mandatory): the row stays a FK-only NON-match for any asserted slug, exactly
     * as a legacy NULL FK once did.</p>
     */
    private void seedTypedServiceForMaster(UUID masterId, String serviceName, String category,
                                           BigDecimal basePrice, UUID serviceTypeId,
                                           boolean defActive, boolean msActive) {
        // FIXED-only delegation (price_max NULL) — preserves the historical shape
        // that all category/slug-membership callers rely on.
        seedTypedServiceForMaster(masterId, serviceName, category, "FIXED",
                basePrice, null, serviceTypeId, defActive, msActive);
    }

    /**
     * RANGE-capable overload of {@link #seedTypedServiceForMaster}: seeds an
     * INDEPENDENT_MASTER-owned typed service definition with an explicit
     * {@code priceType} ("FIXED" or "RANGE") and {@code priceMax} ceiling, plus a
     * {@code master_services} link, then refreshes
     * {@code masters.min_effective_price}. Honours the V67
     * {@code chk_service_def_price_mode} CHECK: FIXED → {@code price_max} NULL;
     * RANGE → {@code price_max} >= {@code base_price}. Backs the per-slug
     * scoped-price regression where a master carries BOTH a FIXED service on one
     * service-type and a RANGE service on another.
     */
    private void seedTypedServiceForMaster(UUID masterId, String serviceName, String category,
                                           String priceType, BigDecimal basePrice, BigDecimal priceMax,
                                           UUID serviceTypeId, boolean defActive, boolean msActive) {
        // service_type_id is mandatory (V111 NOT NULL). A null argument marks the
        // historical "type-less / FK-only NON-match" intent — substitute an
        // unrelated seeded type that differs from every asserted slug, so the row
        // stays excluded from any serviceTypeSlugs search exactly as NULL once did.
        UUID typeId = serviceTypeId != null ? serviceTypeId : unrelatedServiceTypeId();
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions " +
                        "(id, owner_type, owner_id, name, category, service_type_id, base_duration_minutes, base_price, price_type, price_max, buffer_minutes_after, is_active, created_at, updated_at) " +
                        "VALUES (?, 'INDEPENDENT_MASTER', ?, ?, ?, ?, 60, ?, ?, ?, 0, ?, NOW(), NOW())",
                serviceDefId, masterId, serviceName, category, typeId,
                basePrice, priceType, priceMax, defActive);

        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, NOW(), NOW())",
                UUID.randomUUID(), masterId, serviceDefId, msActive);

        jdbcTemplate.update(
                "UPDATE masters SET min_effective_price = (" +
                "  SELECT MIN(COALESCE(ms2.price_override, sd2.base_price))" +
                "  FROM master_services ms2" +
                "  JOIN service_definitions sd2 ON sd2.id = ms2.service_def_id" +
                "  WHERE ms2.master_id = ? AND ms2.is_active = true AND sd2.is_active = true" +
                ") WHERE id = ?",
                masterId, masterId);
    }

    /**
     * Seeds a SALON-owned FIXED-priced service definition with a controllable
     * {@code service_type_id} and {@code is_active} flags, plus a
     * {@code master_services} link for the given salon master. Backs the salon
     * per-service-filter tests (the salon EXISTS reaches active masters' active
     * services).
     *
     * <p>A {@code null} {@code serviceTypeId} is substituted with an
     * {@link #unrelatedServiceTypeId() unrelated seeded type} (V111 made the FK
     * mandatory): the row stays a FK-only NON-match for any asserted slug, exactly
     * as a legacy NULL FK once did.</p>
     */
    private void seedTypedSalonServiceForMaster(UUID masterId, UUID salonId, String serviceName,
                                                String category, BigDecimal basePrice, UUID serviceTypeId,
                                                boolean defActive, boolean msActive) {
        UUID typeId = serviceTypeId != null ? serviceTypeId : unrelatedServiceTypeId();
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions " +
                        "(id, owner_type, owner_id, name, category, service_type_id, base_duration_minutes, base_price, price_type, buffer_minutes_after, is_active, created_at, updated_at) " +
                        "VALUES (?, 'SALON', ?, ?, ?, ?, 60, ?, 'FIXED', 0, ?, NOW(), NOW())",
                serviceDefId, salonId, serviceName, category, typeId, basePrice, defActive);

        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, NOW(), NOW())",
                UUID.randomUUID(), masterId, serviceDefId, msActive);
    }

    /**
     * Seeds an active salon in {@code city} whose active SALON_MASTER offers a
     * single active FIXED service in {@code category} (carrying an unrelated
     * seeded service_type_id — this path asserts on category only, never on the
     * type FK). Backs the salon category-filter regression tests where each
     * salon's discovery eligibility hinges solely on the category of its one
     * offered service.
     */
    private UUID seedSalonOfferingCategory(String city, String category, String serviceName) {
        UUID salonId = seedActiveSalon(city, null);
        UUID masterId = seedSalonMasterFor(salonId, city, "4.00");
        seedTypedSalonServiceForMaster(masterId, salonId, serviceName, category,
                new BigDecimal("300.00"), null, true, true);
        return salonId;
    }

    /**
     * Seeds an INDEPENDENT_MASTER with explicit first/last name on the user row
     * (the generic {@link #seedMaster} leaves names null, which the name-search
     * tests need populated). City FK lives on the user row.
     */
    private UUID seedNamedIndependentMaster(String city, String avgRating,
                                            String firstName, String lastName) {
        UUID cityId = majorCityIdByName(city);

        UUID userId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, first_name, last_name, city, city_id, is_active, email_verified) " +
                        "VALUES (?, ?, ?, 'INDEPENDENT_MASTER', ?, ?, ?, ?, true, true)",
                userId, "named-master-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest", firstName, lastName, city, cityId);

        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, master_type, avg_rating, review_count, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, 'INDEPENDENT_MASTER', ?::numeric, 1, true, NOW(), NOW())",
                masterId, userId, avgRating);
        // Discoverable only with hours (MasterBookabilitySql, 2026-10-05).
        seedUsableScheduleFor(masterId);
        return masterId;
    }

    /**
     * Seeds an active, priced service definition with an explicit (custom)
     * {@code name} plus an active {@code master_services} link, then refreshes
     * {@code masters.min_effective_price}. Used by the service-name search and
     * {@code serviceNames}-population tests where the name must be deterministic.
     */
    private void seedNamedServiceForMaster(UUID masterId, String serviceName,
                                           String category, BigDecimal basePrice) {
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions " +
                        "(id, owner_type, owner_id, name, category, service_type_id, base_duration_minutes, base_price, buffer_minutes_after, is_active, created_at, updated_at) " +
                        "VALUES (?, 'INDEPENDENT_MASTER', ?, ?, ?, ?, 60, ?, 0, true, NOW(), NOW())",
                serviceDefId, masterId, serviceName, category, unrelatedServiceTypeId(), basePrice);

        UUID msId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, true, NOW(), NOW())",
                msId, masterId, serviceDefId);

        jdbcTemplate.update(
                "UPDATE masters SET min_effective_price = (" +
                "  SELECT MIN(COALESCE(ms2.price_override, sd2.base_price))" +
                "  FROM master_services ms2" +
                "  JOIN service_definitions sd2 ON sd2.id = ms2.service_def_id" +
                "  WHERE ms2.master_id = ? AND ms2.is_active = true AND sd2.is_active = true" +
                ") WHERE id = ?",
                masterId, masterId);
    }

    /**
     * Seeds an active, priced RANGE service definition (floor {@code basePrice},
     * ceiling {@code priceMax}) owned by the independent master, plus an active
     * {@code master_services} link, then refreshes
     * {@code masters.min_effective_price}. Honours the V67
     * {@code chk_service_def_price_mode} CHECK: RANGE requires
     * {@code price_max >= base_price}. Used by the master priceMax discriminator
     * test where the ceiling must strictly exceed the floor.
     */
    private void seedRangeServiceForMaster(UUID masterId, String serviceName,
                                           String category, BigDecimal basePrice, BigDecimal priceMax) {
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions " +
                        "(id, owner_type, owner_id, name, category, service_type_id, base_duration_minutes, base_price, price_type, price_max, buffer_minutes_after, is_active, created_at, updated_at) " +
                        "VALUES (?, 'INDEPENDENT_MASTER', ?, ?, ?, ?, 60, ?, 'RANGE', ?, 0, true, NOW(), NOW())",
                serviceDefId, masterId, serviceName, category, unrelatedServiceTypeId(), basePrice, priceMax);

        UUID msId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, true, NOW(), NOW())",
                msId, masterId, serviceDefId);

        jdbcTemplate.update(
                "UPDATE masters SET min_effective_price = (" +
                "  SELECT MIN(COALESCE(ms2.price_override, sd2.base_price))" +
                "  FROM master_services ms2" +
                "  JOIN service_definitions sd2 ON sd2.id = ms2.service_def_id" +
                "  WHERE ms2.master_id = ? AND ms2.is_active = true AND sd2.is_active = true" +
                ") WHERE id = ?",
                masterId, masterId);
    }

    /** Seeds a SALON_OWNER + an active salon with an explicit name in the given city. */
    private UUID seedNamedSalon(String city, String name) {
        UUID cityId = majorCityIdByName(city);

        UUID ownerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                ownerId, "named-salon-owner-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest");

        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, city, city_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, true, NOW(), NOW())",
                salonId, ownerId, name, city, cityId);
        return salonId;
    }

    /**
     * Seeds an active, named salon in {@code city} plus one SALON_MASTER, one
     * named SALON-owned service definition and the {@code master_services} link
     * — with the three discovery {@code is_active} flags individually
     * controllable. Backs the salon service-name search active-only guard: the
     * widened {@code q} EXISTS clause requires the master, the link AND the
     * definition to all be active, so a term carried only by an inactive layer
     * must not surface the salon. The salon itself is always active (the term is
     * not in its name).
     */
    private UUID seedSalonWithNamedService(String city, String salonName, String serviceName,
                                           boolean masterActive, boolean msActive, boolean defActive) {
        UUID salonId = seedNamedSalon(city, salonName);

        UUID masterUserId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, city, is_active, email_verified) " +
                        "VALUES (?, ?, ?, 'SALON_MASTER', ?, ?, true, true)",
                masterUserId, "svc-name-master-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest", salonId, city);

        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'SALON_MASTER', 4.0::numeric, 1, ?, NOW(), NOW())",
                masterId, masterUserId, salonId, masterActive);
        seedUsableScheduleFor(masterId);

        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions " +
                        "(id, owner_type, owner_id, name, category, service_type_id, base_duration_minutes, base_price, price_type, buffer_minutes_after, is_active, created_at, updated_at) " +
                        "VALUES (?, 'SALON', ?, ?, 'EYEBROW', ?, 60, 300.00, 'FIXED', 0, ?, NOW(), NOW())",
                serviceDefId, salonId, serviceName, unrelatedServiceTypeId(), defActive);

        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, NOW(), NOW())",
                UUID.randomUUID(), masterId, serviceDefId, msActive);
        return salonId;
    }

    /**
     * Resolves the Nth Flyway-seeded {@code city_districts.id} of a city by the
     * city's Ukrainian name (V53 KATOTTH seed). Київ has multiple urban
     * districts; the deterministic {@code ORDER BY katotth_code} makes index
     * {@code 0} and {@code 1} stable across runs. Reference data — never
     * deleted by {@code cleanDb()}.
     */
    private UUID districtIdInCity(String cityNameUk, int index) {
        return jdbcTemplate.queryForObject(
                "SELECT cd.id FROM city_districts cd " +
                        "JOIN cities c ON c.id = cd.city_id " +
                        "WHERE c.name_uk = ? ORDER BY cd.katotth_code OFFSET ? LIMIT 1",
                UUID.class, cityNameUk, index);
    }

    /**
     * Seeds a {@code SALON_ADMIN} user with a backing {@code masters} row in
     * the given city. A SALON_ADMIN must never surface in public master
     * discovery regardless of having a masters row — the Phase 19.7
     * {@code AND u.role = 'INDEPENDENT_MASTER'} equality predicate (data + count)
     * is what enforces it (it replaced the earlier {@code <> 'SALON_ADMIN'}
     * exclusion that still let SALON_MASTER leak in).
     */
    private UUID seedSalonAdminMaster(String city, String avgRating) {
        UUID cityId = majorCityIdByName(city);

        UUID ownerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                ownerId, "admin-owner-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest");

        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, city, city_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, true, NOW(), NOW())",
                salonId, ownerId, "AdminSalon-" + salonId, city, cityId);

        UUID adminUserId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, city, city_id, is_active, email_verified) " +
                        "VALUES (?, ?, ?, 'SALON_ADMIN', ?, ?, ?, true, true)",
                adminUserId, "salon-admin-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest", salonId, city, cityId);

        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'SALON_MASTER', ?::numeric, 1, true, NOW(), NOW())",
                masterId, adminUserId, salonId, avgRating);
        seedUsableScheduleFor(masterId);
        return masterId;
    }

    /**
     * Seeds a SALON_OWNER + a salon stamped with {@code salonDistrictId}, plus
     * an employed SALON_MASTER whose own user row carries
     * {@code userDistrictId} (may differ from the salon's, or be {@code null}).
     * Proves the salon link wins at query time and is never denormalised onto
     * the master/user row.
     */
    private UUID seedSalonMasterWithSalonDistrictAndUserDistrict(
            String city, UUID salonDistrictId, UUID userDistrictId, String avgRating) {
        UUID cityId = majorCityIdByName(city);

        UUID ownerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                ownerId, "dist-owner-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest");

        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, city, city_id, district_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, true, NOW(), NOW())",
                salonId, ownerId, "DistSalon-" + salonId, city, cityId, salonDistrictId);

        UUID masterUserId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, city, city_id, district_id, is_active, email_verified) " +
                        "VALUES (?, ?, ?, 'SALON_MASTER', ?, ?, ?, ?, true, true)",
                masterUserId, "dist-master-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest", salonId, city, cityId, userDistrictId);

        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'SALON_MASTER', ?::numeric, 1, true, NOW(), NOW())",
                masterId, masterUserId, salonId, avgRating);
        seedUsableScheduleFor(masterId);
        return masterId;
    }

    /**
     * Seeds an INDEPENDENT_MASTER (no {@code salon_id}) whose own user row
     * carries the district FK. With no salon link the
     * {@code COALESCE(sal.district_id, u.district_id)} expression falls through
     * to the user row.
     */
    private UUID seedIndependentMasterInDistrict(String city, UUID districtId, String avgRating) {
        UUID cityId = majorCityIdByName(city);

        UUID userId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, city, city_id, district_id, is_active, email_verified) " +
                        "VALUES (?, ?, ?, 'INDEPENDENT_MASTER', ?, ?, ?, true, true)",
                userId, "indep-master-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest", city, cityId, districtId);

        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, master_type, avg_rating, review_count, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, 'INDEPENDENT_MASTER', ?::numeric, 1, true, NOW(), NOW())",
                masterId, userId, avgRating);
        // Discoverable only with hours (MasterBookabilitySql, 2026-10-05).
        seedUsableScheduleFor(masterId);
        BookableMasterSeeder.assignNewIndependentService(jdbcTemplate, masterId);
        return masterId;
    }

    /** Seeds a SALON_OWNER + an active salon stamped with a district FK. */
    private UUID seedSalonInDistrict(String city, UUID districtId, String name) {
        UUID cityId = majorCityIdByName(city);

        UUID ownerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                ownerId, "dsalon-owner-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest");

        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, city, city_id, district_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, true, NOW(), NOW())",
                salonId, ownerId, name, city, cityId, districtId);
        // Discoverable only with >=1 bookable master (MasterBookabilitySql, 2026-10-05).
        BookableMasterSeeder.addBookableSalonMaster(jdbcTemplate, salonId);
        return salonId;
    }

    /** Percent-encodes a query-parameter value (UTF-8). */
    private static String enc(String raw) {
        return java.net.URLEncoder.encode(raw, java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Builds a concrete {@link java.net.URI} from an already-encoded path+query
     * string so {@link TestRestTemplate} treats it as a final URI and does NOT
     * re-expand/re-encode it as a URI template (which would double-encode a
     * pre-encoded {@code %25} into {@code %2525}). Required by the literal-{@code %}
     * escaping tests where the query value carries percent-encoded metacharacters.
     *
     * <p>The URI is built absolute (against the random server port) because
     * {@link TestRestTemplate} only prepends its root URI for String templates,
     * not for a concrete {@link java.net.URI} argument.
     */
    private java.net.URI rawUri(String encodedPathAndQuery) {
        return java.net.URI.create("http://localhost:" + port + encodedPathAndQuery);
    }

    // Per-request unique source IP. The new AuthRateLimitFilter throttles
    // GET /api/v1/search/** at 40 req/60 s PER IP (searchBuckets). This class
    // fires 60+ search GETs which, from a single loopback IP, would exhaust that
    // bucket mid-suite — and Apache HC5's DefaultHttpRequestRetryStrategy HONORS
    // the 429 `Retry-After: 60` header, sleeping 60 s and timing the test out
    // (the SlowTestExtension 10 s ceiling). Stamping a fresh X-Real-IP per
    // request gives each call its own per-IP bucket (ClientIpResolver keys on
    // that header), so the real throttle stays active in prod
    // while these high-volume same-host ITs never trip it. The dedicated
    // SearchGetRateLimitRegressionTest exercises the throttle itself.
    private static final java.util.concurrent.atomic.AtomicInteger IP_SEQ =
            new java.util.concurrent.atomic.AtomicInteger();

    private static HttpHeaders anonymousHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
        // Unique synthetic client IP per request — 10.x.x.x, distinct each call.
        int n = IP_SEQ.incrementAndGet();
        ClientIpHeaders.set(headers, "10." + ((n >> 16) & 0xFF) + "." + ((n >> 8) & 0xFF) + "." + (n & 0xFF));
        return headers;
    }

    private static org.springframework.http.HttpEntity<Void> anonymous() {
        return new org.springframework.http.HttpEntity<>(anonymousHeaders());
    }

    /**
     * Creates an {@code INDEPENDENT_MASTER} user (no salon) and a {@code masters}
     * row stamped with the city FK on the USER row — all rows active by default.
     * Returns the masters.id for downstream wiring.
     *
     * <p><b>Phase 19.7 (decision 7):</b> {@code /search/masters} returns
     * {@code INDEPENDENT_MASTER} only. The generic master-discovery scenarios in
     * this class (locality / category / price / rating / active-flag / dynamic
     * SQL / label resolution) are role-agnostic mechanics; they are seeded as
     * independent masters so they exercise the discovery pipeline rather than
     * being blanket-excluded by the new role predicate. An independent master's
     * discovery locality is its own user-row {@code city_id}
     * (the {@code COALESCE(sal.city_id, u.city_id)} salon branch is NULL — no
     * salon link). SALON_MASTER salon-link locality + the new exclusion are
     * covered by their own dedicated tests below.
     */
    private UUID seedMaster(String city, String avgRating) {
        UUID cityId = majorCityIdByName(city);

        UUID masterUserId = UUID.randomUUID();
        String masterEmail = "search-master-" + UUID.randomUUID() + "@beautica.test";
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, city, city_id, is_active, email_verified) " +
                        "VALUES (?, ?, ?, 'INDEPENDENT_MASTER', ?, ?, true, true)",
                masterUserId, masterEmail, "$2a$04$placeholdervaluefortestonlydigest", city, cityId);

        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, master_type, avg_rating, review_count, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, 'INDEPENDENT_MASTER', ?::numeric, 1, true, NOW(), NOW())",
                masterId, masterUserId, avgRating);
        // Discoverable only with hours (MasterBookabilitySql, 2026-10-05).
        seedUsableScheduleFor(masterId);

        return masterId;
    }

    /**
     * Seeds a SALON_OWNER + salon + an employed SALON_MASTER (+ masters row)
     * in the given city. Used by the dedicated Phase 19.7 exclusion test that
     * asserts a SALON_MASTER never surfaces in {@code /search/masters} (it is
     * reachable only via the salon page). The master's discovery locality
     * resolves through the salon link at query time.
     */
    private UUID seedEmployedSalonMaster(String city, String avgRating) {
        UUID cityId = majorCityIdByName(city);

        UUID ownerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                ownerId, "search-emp-owner-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest");

        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, city, city_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, true, NOW(), NOW())",
                salonId, ownerId, "EmpSalon-" + salonId, city, cityId);

        UUID masterUserId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, salon_id, city, is_active, email_verified) " +
                        "VALUES (?, ?, ?, 'SALON_MASTER', ?, ?, true, true)",
                masterUserId, "search-emp-master-" + UUID.randomUUID() + "@beautica.test",
                "$2a$04$placeholdervaluefortestonlydigest", salonId, city);

        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'SALON_MASTER', ?::numeric, 1, true, NOW(), NOW())",
                masterId, masterUserId, salonId, avgRating);
        seedUsableScheduleFor(masterId);

        return masterId;
    }

    /**
     * Convenience: seeds a DISCOVERABLE master — one owned active service plus hours — for tests
     * that do not care about the service itself (MasterBookabilitySql: a master with no active
     * service is not listed, 2026-10-05). The JDBC service leaves {@code min_effective_price} NULL.
     */
    private UUID seedMasterWithCity(String city, String avgRating) {
        UUID masterId = seedMaster(city, avgRating);
        BookableMasterSeeder.assignNewIndependentService(jdbcTemplate, masterId);
        return masterId;
    }

    /** {@link #seedNamedIndependentMaster} made discoverable with one owned active service. */
    private UUID seedBookableNamedIndependentMaster(String city, String avgRating,
                                                    String firstName, String lastName) {
        UUID masterId = seedNamedIndependentMaster(city, avgRating, firstName, lastName);
        BookableMasterSeeder.assignNewIndependentService(jdbcTemplate, masterId);
        return masterId;
    }

    /** {@link #seedActiveSalon} made discoverable with one bookable SALON_MASTER (500.00 service). */
    private UUID seedBookableActiveSalon(String city, String region) {
        UUID salonId = seedActiveSalon(city, region);
        BookableMasterSeeder.addBookableSalonMaster(jdbcTemplate, salonId);
        return salonId;
    }

    /** {@link #seedNamedSalon} made discoverable with one bookable SALON_MASTER (500.00 service). */
    private UUID seedBookableNamedSalon(String city, String name) {
        UUID salonId = seedNamedSalon(city, name);
        BookableMasterSeeder.addBookableSalonMaster(jdbcTemplate, salonId);
        return salonId;
    }

    /**
     * Seeds an INDEPENDENT_MASTER in the given city with an explicit
     * {@code review_count} (overriding the {@code seedMaster} default of 1) so
     * the {@code sort=REVIEWS_DESC} ordering test has a deterministic spread.
     */
    private UUID seedMasterWithReviewCount(String city, String avgRating, int reviewCount) {
        UUID masterId = seedMaster(city, avgRating);
        jdbcTemplate.update(
                "UPDATE masters SET review_count = ? WHERE id = ?", reviewCount, masterId);
        return masterId;
    }

    /**
     * Seeds an active salon in the given city priced by a single FIXED service
     * at {@code fixedPrice}, so its aggregate band collapses to
     * {@code priceMin == priceMax == fixedPrice}. Used by the salon sort tests
     * where each salon must carry a deterministic, distinct price band.
     */
    private UUID seedSalonWithFixedService(String city, BigDecimal fixedPrice) {
        UUID salonId = seedActiveSalon(city, null);
        UUID masterId = seedSalonMasterFor(salonId, city, "4.00");
        seedSalonServiceForMaster(masterId, salonId, "MANICURE", "FIXED",
                fixedPrice, null, true, true);
        return salonId;
    }

    /**
     * Seeds a master plus one active SALON-owned MANICURE service definition
     * priced at {@code basePrice}, with an active {@code master_services} row.
     */
    private UUID seedMasterWithService(String city, String avgRating, BigDecimal basePrice) {
        UUID masterId = seedMaster(city, avgRating);
        seedServiceWithCategory(masterId, masterId, "MANICURE", basePrice, true, true);
        return masterId;
    }

    /**
     * Seeds an INDEPENDENT_MASTER with TWO active FIXED services in the same
     * {@code category}, priced {@code price1} and {@code price2}, so the master's
     * effective price BAND ({@code [min, max]}) is genuinely wider than a single
     * point. This is the fixture the price band-overlap regression net needs: the
     * pre-fix predicate filtered on the whole-catalogue floor only, so a band
     * {@code floor != ceiling} was the precise shape that single-service tests
     * (where {@code floor == ceiling}) could not exercise.
     */
    private UUID seedMasterWithTwoServices(String city, String avgRating, String category,
                                           BigDecimal price1, BigDecimal price2) {
        UUID masterId = seedMaster(city, avgRating);
        seedServiceWithCategory(masterId, masterId, category, price1, true, true);
        seedServiceWithCategory(masterId, masterId, category, price2, true, true);
        return masterId;
    }

    /**
     * Seeds a master plus one active SALON-owned service definition with the
     * given category, priced at {@code basePrice}, and an active
     * {@code master_services} row. Combines the existing {@code seedMaster} +
     * {@code seedServiceWithCategory} idiom into a single call so the
     * multi-filter combination test can express each seed line as one statement.
     */
    private UUID seedMasterWithServiceCategoryAndPrice(String city, String avgRating,
                                                       String category, BigDecimal basePrice) {
        UUID masterId = seedMaster(city, avgRating);
        seedServiceWithCategory(masterId, masterId, category, basePrice, true, true);
        return masterId;
    }

    /**
     * Seeds a master with NO {@code master_services} rows. The underlying
     * {@code seedMaster} already creates an unattached master, so this is a
     * named alias that makes test intent explicit and protects against a
     * future refactor of {@code seedMaster} that starts auto-attaching services.
     */
    private UUID seedMasterWithoutServices(String city, String avgRating) {
        return seedMaster(city, avgRating);
    }

    /**
     * Seeds a SALON_OWNER + an active {@code salons} row in the given city/region.
     * Bypasses the master/user hierarchy because the salon search endpoint only
     * joins {@code salons}; no master or user rows are required.
     */
    private UUID seedActiveSalon(String city, String region) {
        UUID cityId = majorCityIdByName(city);

        UUID ownerId = UUID.randomUUID();
        String ownerEmail = "salon-owner-" + UUID.randomUUID() + "@beautica.test";
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                ownerId, ownerEmail, "$2a$04$placeholdervaluefortestonlydigest");

        // Phase 10.5: salon discovery locality is its own city_id FK (a salon
        // has no salon-to-salon link to resolve through).
        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, city, region, city_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, true, NOW(), NOW())",
                salonId, ownerId, "Salon-" + salonId, city, region, cityId);
        return salonId;
    }

    /**
     * Resolves a Flyway-seeded {@code cities.id} by its canonical Ukrainian
     * name (V53 KATOTTH seed). The taxonomy is reference data — never deleted
     * by {@code cleanDb()} — so this lookup is stable across tests. Used to
     * drive the Phase 10.5 FK location filter ({@code ?location.cityId=})
     * and to stamp {@code salons.city_id} / wire the SALON_MASTER salon link.
     */
    /**
     * Seeds a service definition + master_services row, then refreshes
     * {@code masters.min_effective_price} so that PERF-M2 price-filter tests
     * see the pre-computed column value instead of NULL.
     *
     * <p>The UPDATE mirrors {@code MasterRepository.refreshMinEffectivePrice()}:
     * it recomputes the MIN(COALESCE(price_override, base_price)) over all
     * <em>active</em> master_services + service_definitions rows and writes it
     * back to the masters row. Without this, the directly-seeded test data
     * leaves {@code min_effective_price = NULL}, causing every price-filter
     * integration test to return 0 results.
     *
     * @param defActive   {@code service_definitions.is_active}
     * @param msActive    {@code master_services.is_active}
     */
    private void seedServiceWithCategory(UUID masterId, UUID ownerId, String category,
                                         BigDecimal basePrice, boolean defActive, boolean msActive) {
        // Phase 19.7: independent masters own their service definitions directly
        // (owner_type='INDEPENDENT_MASTER', owner_id = the masters.id). The
        // master-search query joins master_services on master_id regardless of
        // service ownership, so the owner_type does not affect discovery — only
        // the master_services link + the active flags + base_price do.
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions " +
                        "(id, owner_type, owner_id, name, category, service_type_id, base_duration_minutes, base_price, buffer_minutes_after, is_active, created_at, updated_at) " +
                        "VALUES (?, 'INDEPENDENT_MASTER', ?, ?, ?, ?, 60, ?, 0, ?, NOW(), NOW())",
                serviceDefId, ownerId, "Test Service " + serviceDefId, category, unrelatedServiceTypeId(), basePrice, defActive);

        UUID msId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, NOW(), NOW())",
                msId, masterId, serviceDefId, msActive);

        // PERF-M2: keep min_effective_price in sync — mirrors MasterRepository.refreshMinEffectivePrice()
        // so search price filters work on directly-seeded test data.
        jdbcTemplate.update(
                "UPDATE masters SET min_effective_price = (" +
                "  SELECT MIN(COALESCE(ms2.price_override, sd2.base_price))" +
                "  FROM master_services ms2" +
                "  JOIN service_definitions sd2 ON sd2.id = ms2.service_def_id" +
                "  WHERE ms2.master_id = ? AND ms2.is_active = true AND sd2.is_active = true" +
                ") WHERE id = ?",
                masterId, masterId);
    }
}
