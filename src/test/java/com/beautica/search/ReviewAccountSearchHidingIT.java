package com.beautica.search;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.security.ReviewAccountRegistry;
import com.beautica.support.ReviewAccountFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B590 (SRCH-34/35) — review providers in discovery. Real and anonymous viewers never see a review provider (masters,
 * salons, suggestions, totals); a review client sees only review providers; the two sides never share a cache entry
 * (search pages, total memo, suggestion availability); with nothing flagged both viewers see the same full result.
 */
@DisplayName("B590 — review account search hiding (masters, salons, suggestions, caches)")
class ReviewAccountSearchHidingIT extends AbstractIntegrationTest {

    private static final String MASTERS = "/api/v1/search/masters";
    private static final String SALONS = "/api/v1/search/salons";
    private static final String SUGGESTIONS = "/api/v1/search/suggestions";

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ReviewAccountRegistry registry;
    @Autowired private CacheManager cacheManager;

    private BookingTestFixtures fx;
    private ReviewAccountFixtures fixtures;

    @BeforeEach
    void setUp() {
        fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        fixtures = new ReviewAccountFixtures(fx, jdbcTemplate, objectMapper, registry);
        fixtures.clearFlags();
        clearCaches();
    }

    @AfterEach
    void tearDown() {
        fixtures.clearFlags();
    }

    private void clearCaches() {
        cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
    }

    private JsonNode page(String url, String tokenOrNull) throws Exception {
        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET,
                tokenOrNull == null ? HttpEntity.EMPTY : new HttpEntity<>(fx.bearerHeaders(tokenOrNull)), String.class);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(response.getBody()).path("data");
    }

    private List<String> ids(JsonNode page, String field) {
        List<String> ids = new ArrayList<>();
        page.path("data").forEach(item -> ids.add(item.path(field).asText()));
        return ids;
    }

    private List<String> masterIds(String url, String token) throws Exception {
        return ids(page(url, token), "masterId");
    }

    private List<String> salonIds(String url, String token) throws Exception {
        return ids(page(url, token), "salonId");
    }

    private static String s(UUID id) {
        return id.toString();
    }

    // ── masters + salons: both sides, totals ──────────────────────────────────────────────

    @Test
    @DisplayName("anonymous and real client: only real masters and salons, totals exclude review; flagged client: only review, own totals")
    void should_splitMastersAndSalonsBySide_when_bothSidesSeeded() throws Exception {
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider realSalon = fixtures.salon(false);
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        String realClient = fixtures.clientToken(false);
        String reviewClient = fixtures.clientToken(true);
        fixtures.publishFlags();

        for (String token : new String[] {null, realClient}) {
            JsonNode masters = page(MASTERS + "?page=0&size=20", token);
            JsonNode salons = page(SALONS + "?page=0&size=20", token);
            assertThat(ids(masters, "masterId")).containsExactly(s(realMaster.masterId()));
            assertThat(masters.path("totalElements").asLong()).isEqualTo(1);
            assertThat(ids(salons, "salonId")).containsExactly(s(realSalon.salonId()));
            assertThat(salons.path("totalElements").asLong()).isEqualTo(1);
        }

        JsonNode masters = page(MASTERS + "?page=0&size=20", reviewClient);
        JsonNode salons = page(SALONS + "?page=0&size=20", reviewClient);
        assertThat(ids(masters, "masterId")).containsExactly(s(reviewMaster.masterId()));
        assertThat(masters.path("totalElements").asLong()).isEqualTo(1);
        assertThat(ids(salons, "salonId")).containsExactly(s(reviewSalon.salonId()));
        assertThat(salons.path("totalElements").asLong()).isEqualTo(1);
    }

    @Test
    @DisplayName("free-text q and the service-type filter keep the side too (the dynamic salon path and the q cache)")
    void should_keepSide_when_queryOrServiceFilterIsUsed() throws Exception {
        ReviewAccountFixtures.SalonProvider realSalon = fixtures.salon(false);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        String reviewClient = fixtures.clientToken(true);
        fixtures.publishFlags();
        String slug = jdbcTemplate.queryForObject(
                "SELECT st.slug FROM service_types st JOIN service_definitions sd ON sd.service_type_id = st.id "
                        + "WHERE sd.owner_id = ? LIMIT 1", String.class, realMaster.masterId());

        assertThat(salonIds(SALONS + "?q=Salon&page=0&size=20", null)).containsExactly(s(realSalon.salonId()));
        assertThat(salonIds(SALONS + "?q=Salon&page=0&size=20", reviewClient)).containsExactly(s(reviewSalon.salonId()));
        assertThat(salonIds(SALONS + "?serviceTypeSlugs=" + slug + "&page=0&size=20", null))
                .containsExactly(s(realSalon.salonId()));
        assertThat(salonIds(SALONS + "?serviceTypeSlugs=" + slug + "&page=0&size=20", reviewClient))
                .containsExactly(s(reviewSalon.salonId()));
        assertThat(masterIds(MASTERS + "?serviceTypeSlugs=" + slug + "&page=0&size=20", null))
                .containsExactly(s(realMaster.masterId()));
        assertThat(masterIds(MASTERS + "?serviceTypeSlugs=" + slug + "&page=0&size=20", reviewClient))
                .containsExactly(s(reviewMaster.masterId()));
    }

    @Test
    @DisplayName("a rating filter (the dynamic path) keeps the side and the totals, masters and salons")
    void should_keepSide_when_minRating() throws Exception {
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider realSalon = fixtures.salon(false);
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        String reviewClient = fixtures.clientToken(true);
        fixtures.publishFlags();
        jdbcTemplate.update("UPDATE masters SET avg_rating = 4.50, review_count = 1 WHERE id IN (?, ?)",
                realMaster.masterId(), reviewMaster.masterId());
        jdbcTemplate.update("UPDATE salons SET avg_rating = 4.50, review_count = 1 WHERE id IN (?, ?)",
                realSalon.salonId(), reviewSalon.salonId());
        String query = "?minRating=4&page=0&size=20";

        for (String token : new String[] {null, reviewClient}) {
            boolean review = token != null;
            JsonNode masters = page(MASTERS + query, token);
            JsonNode salons = page(SALONS + query, token);

            assertThat(ids(masters, "masterId"))
                    .containsExactly(s(review ? reviewMaster.masterId() : realMaster.masterId()));
            assertThat(masters.path("totalElements").asLong()).isEqualTo(1);
            assertThat(ids(salons, "salonId"))
                    .containsExactly(s(review ? reviewSalon.salonId() : realSalon.salonId()));
            assertThat(salons.path("totalElements").asLong()).isEqualTo(1);
        }
    }

    // ── real <-> real ─────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("real <-> real: nothing flagged, anonymous and a real client see the SAME full masters and salons, same totals")
    void should_changeNothing_when_noAccountIsFlagged() throws Exception {
        ReviewAccountFixtures.IndependentMaster m1 = fixtures.independentMaster(false);
        ReviewAccountFixtures.IndependentMaster m2 = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider s1 = fixtures.salon(false);
        ReviewAccountFixtures.SalonProvider s2 = fixtures.salon(false);
        String realClient = fixtures.clientToken(false);
        fixtures.publishFlags();

        JsonNode anonMasters = page(MASTERS + "?page=0&size=20", null);
        JsonNode clientMasters = page(MASTERS + "?page=0&size=20", realClient);
        JsonNode anonSalons = page(SALONS + "?page=0&size=20", null);
        JsonNode clientSalons = page(SALONS + "?page=0&size=20", realClient);

        assertThat(ids(anonMasters, "masterId")).containsExactlyInAnyOrder(s(m1.masterId()), s(m2.masterId()));
        assertThat(ids(clientMasters, "masterId")).isEqualTo(ids(anonMasters, "masterId"));
        assertThat(anonMasters.path("totalElements").asLong()).isEqualTo(2);
        assertThat(clientMasters.path("totalElements").asLong()).isEqualTo(2);
        assertThat(ids(anonSalons, "salonId")).containsExactlyInAnyOrder(s(s1.salonId()), s(s2.salonId()));
        assertThat(ids(clientSalons, "salonId")).isEqualTo(ids(anonSalons, "salonId"));
        assertThat(anonSalons.path("totalElements").asLong()).isEqualTo(2);
    }

    // ── cache isolation ───────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("cache: real search first, then a review viewer with IDENTICAL params gets the review answer (not the cached real page)")
    void should_notServeCachedRealPageToReviewViewer_when_realSearchedFirst() throws Exception {
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider realSalon = fixtures.salon(false);
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        String reviewClient = fixtures.clientToken(true);
        fixtures.publishFlags();
        String url = MASTERS + "?page=0&size=20";
        String salonUrl = SALONS + "?page=0&size=20";

        assertThat(masterIds(url, null)).containsExactly(s(realMaster.masterId()));
        assertThat(salonIds(salonUrl, null)).containsExactly(s(realSalon.salonId()));
        // the second real read is a cache hit and stays real
        assertThat(masterIds(url, null)).containsExactly(s(realMaster.masterId()));

        assertThat(masterIds(url, reviewClient)).containsExactly(s(reviewMaster.masterId()));
        assertThat(salonIds(salonUrl, reviewClient)).containsExactly(s(reviewSalon.salonId()));
        assertThat(masterIds(url, null)).containsExactly(s(realMaster.masterId()));
    }

    @Test
    @DisplayName("cache: review viewer first, then an anonymous viewer with IDENTICAL params gets the real answer (the reverse leak)")
    void should_notServeCachedReviewPageToRealViewer_when_reviewSearchedFirst() throws Exception {
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider realSalon = fixtures.salon(false);
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        String reviewClient = fixtures.clientToken(true);
        fixtures.publishFlags();
        String url = MASTERS + "?page=0&size=20";
        String salonUrl = SALONS + "?page=0&size=20";

        assertThat(masterIds(url, reviewClient)).containsExactly(s(reviewMaster.masterId()));
        assertThat(salonIds(salonUrl, reviewClient)).containsExactly(s(reviewSalon.salonId()));

        assertThat(masterIds(url, null)).containsExactly(s(realMaster.masterId()));
        assertThat(salonIds(salonUrl, null)).containsExactly(s(realSalon.salonId()));
    }

    @Test
    @DisplayName("total memo: an out-of-range page memoised for the real side never short-circuits the review side's in-range page")
    void should_keepTotalMemoPerSide_when_pagesAreMemoised() throws Exception {
        fixtures.independentMaster(false);
        ReviewAccountFixtures.IndependentMaster review1 = fixtures.independentMaster(true);
        ReviewAccountFixtures.IndependentMaster review2 = fixtures.independentMaster(true);
        String reviewClient = fixtures.clientToken(true);
        fixtures.publishFlags();
        String secondPage = MASTERS + "?page=1&size=1";

        // real side: 1 master -> page 1 is empty and its total (1) is memoised
        JsonNode real = page(secondPage, null);
        assertThat(ids(real, "masterId")).isEmpty();
        assertThat(real.path("totalElements").asLong()).isEqualTo(1);

        // review side: 2 masters -> page 1 holds the second one; a shared memo (offset 1 >= 1) would have emptied it
        JsonNode review = page(secondPage, reviewClient);
        assertThat(ids(review, "masterId")).hasSize(1).isSubsetOf(s(review1.masterId()), s(review2.masterId()));
        assertThat(review.path("totalElements").asLong()).isEqualTo(2);
    }

    // ── suggestions ───────────────────────────────────────────────────────────────────────

    private record TypeRow(UUID id, String slug, String nameUk) {
    }

    private List<TypeRow> selectableTypes() {
        return jdbcTemplate.query(
                "SELECT st.id, st.slug, st.name_uk FROM service_types st "
                        + "JOIN platform_categories pc ON pc.name = st.platform_category_name "
                        + "WHERE st.is_active = TRUE AND pc.active = TRUE AND pc.status = 'APPROVED' "
                        + "AND st.name_uk ~ '^[А-Яа-яІіЇїЄєҐґ ]{6,20}$' ORDER BY st.name_uk LIMIT 4",
                (rs, i) -> new TypeRow((UUID) rs.getObject("id"), rs.getString("slug"), rs.getString("name_uk")));
    }

    private List<String> suggestionSlugs(String nameUk, String tokenOrNull) throws Exception {
        ResponseEntity<String> response = restTemplate.exchange(SUGGESTIONS + "?q={q}", HttpMethod.GET,
                tokenOrNull == null ? HttpEntity.EMPTY : new HttpEntity<>(fx.bearerHeaders(tokenOrNull)), String.class,
                nameUk);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        List<String> slugs = new ArrayList<>();
        objectMapper.readTree(response.getBody()).path("data").forEach(item -> slugs.add(item.path("serviceTypeSlug").asText()));
        return slugs;
    }

    @Test
    @DisplayName("suggestions: a service type offered only by review providers is suggested to a review client only, and the caches never cross")
    void should_splitSuggestionsBySide_when_typesDifferPerSide() throws Exception {
        List<TypeRow> types = selectableTypes();
        TypeRow realType = types.get(0);
        TypeRow reviewMasterType = types.get(1);
        TypeRow reviewSalonType = types.get(2);
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        jdbcTemplate.update("UPDATE service_definitions SET service_type_id = ? WHERE owner_id = ?",
                realType.id(), realMaster.masterId());
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        jdbcTemplate.update("UPDATE service_definitions SET service_type_id = ? WHERE owner_id = ?",
                reviewMasterType.id(), reviewMaster.masterId());
        jdbcTemplate.update("UPDATE service_definitions SET service_type_id = ? WHERE owner_id = ?",
                reviewSalonType.id(), reviewSalon.salonId());
        String reviewClient = fixtures.clientToken(true);
        fixtures.publishFlags();

        // real viewer first (fills the real-side caches), then the review viewer with identical requests
        assertThat(suggestionSlugs(realType.nameUk(), null)).contains(realType.slug());
        assertThat(suggestionSlugs(reviewMasterType.nameUk(), null)).doesNotContain(reviewMasterType.slug());
        assertThat(suggestionSlugs(reviewSalonType.nameUk(), null)).doesNotContain(reviewSalonType.slug());

        assertThat(suggestionSlugs(reviewMasterType.nameUk(), reviewClient)).contains(reviewMasterType.slug());
        assertThat(suggestionSlugs(reviewSalonType.nameUk(), reviewClient)).contains(reviewSalonType.slug());
        assertThat(suggestionSlugs(realType.nameUk(), reviewClient)).doesNotContain(realType.slug());

        // and back: the review answers did not poison the real side
        assertThat(suggestionSlugs(realType.nameUk(), null)).contains(realType.slug());
        assertThat(suggestionSlugs(reviewMasterType.nameUk(), null)).doesNotContain(reviewMasterType.slug());
    }
}
