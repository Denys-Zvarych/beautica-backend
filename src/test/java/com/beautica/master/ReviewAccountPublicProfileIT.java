package com.beautica.master;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.security.ReviewAccountRegistry;
import com.beautica.support.HibernateStatistics;
import com.beautica.support.ReviewAccountFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.stat.Statistics;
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

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B590 (SRCH-34/35) — public profile and slot hiding. A hidden provider answers the SAME 404 as an unknown id (body equal
 * bar the timestamp); a provider reads its own side normally; with nothing flagged (and with flagged providers elsewhere)
 * a real provider's profile is unchanged AND costs the same number of statements.
 */
@DisplayName("B590 — review provider profiles and slots (SRCH-34/35)")
class ReviewAccountPublicProfileIT extends AbstractIntegrationTest {

    private static final ZoneId KYIV = ZoneId.of("Europe/Kyiv");

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ReviewAccountRegistry registry;
    @Autowired private CacheManager cacheManager;
    @Autowired private EntityManagerFactory emf;

    private ReviewAccountFixtures fixtures;
    private BookingTestFixtures fx;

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

    private ResponseEntity<String> get(String path, String tokenOrNull) {
        return restTemplate.exchange(path, HttpMethod.GET,
                tokenOrNull == null ? HttpEntity.EMPTY : new HttpEntity<>(fx.bearerHeaders(tokenOrNull)), String.class);
    }

    private String slotsUrl(UUID masterId, UUID serviceId) {
        return "/api/v1/masters/" + masterId + "/slots?date=" + LocalDate.now(KYIV).plusDays(2)
                + "&serviceId=" + serviceId;
    }

    private String daysUrl(UUID masterId, UUID serviceIdOrNull) {
        LocalDate from = LocalDate.now(KYIV).plusDays(1);
        return "/api/v1/masters/" + masterId + "/working-days?from=" + from + "&to=" + from.plusDays(7)
                + (serviceIdOrNull == null ? "" : "&serviceId=" + serviceIdOrNull);
    }

    private void assertSameAsUnknown(ResponseEntity<String> hidden, ResponseEntity<String> unknown) throws Exception {
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(hidden.getStatusCode()).as(hidden.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(fixtures.body(hidden)).isEqualTo(fixtures.body(unknown));
    }

    /** For an endpoint whose unknown-id answer is not a 404 (schedule-shape working-days): equal response, either way. */
    private void assertSameResponseAsUnknown(ResponseEntity<String> hidden, ResponseEntity<String> unknown) throws Exception {
        assertThat(hidden.getStatusCode()).isEqualTo(unknown.getStatusCode());
        assertThat(fixtures.body(hidden)).isEqualTo(fixtures.body(unknown));
    }

    @Test
    @DisplayName("anonymous and real viewers: review master, review salon, a review salon's master, slots and working-days all answer the unknown-id 404")
    void should_answerUnknownId404_when_realViewerOpensReviewProvider() throws Exception {
        ReviewAccountFixtures.IndependentMaster master = fixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider salon = fixtures.salon(true);
        fixtures.publishFlags();
        String realClient = fixtures.clientToken(false);
        UUID unknown = UUID.randomUUID();

        assertSameAsUnknown(get("/api/v1/masters/" + master.masterId(), null), get("/api/v1/masters/" + unknown, null));
        assertSameAsUnknown(get("/api/v1/masters/" + master.masterId(), realClient),
                get("/api/v1/masters/" + unknown, realClient));
        assertSameAsUnknown(get("/api/v1/salons/" + salon.salonId(), null), get("/api/v1/salons/" + unknown, null));
        assertSameAsUnknown(get("/api/v1/masters/" + salon.masterId(), null), get("/api/v1/masters/" + unknown, null));
        assertSameAsUnknown(get(slotsUrl(master.masterId(), master.serviceId()), realClient),
                get(slotsUrl(unknown, master.serviceId()), realClient));
        assertSameAsUnknown(get(slotsUrl(salon.masterId(), salon.serviceId()), realClient),
                get(slotsUrl(unknown, salon.serviceId()), realClient));
        assertSameAsUnknown(get(daysUrl(master.masterId(), master.serviceId()), realClient),
                get(daysUrl(unknown, master.serviceId()), realClient));
        assertSameResponseAsUnknown(get(daysUrl(master.masterId(), null), realClient), get(daysUrl(unknown, null), realClient));
    }

    @Test
    @DisplayName("flagged client: real master, real salon, slots and working-days answer the unknown-id 404; review providers open (200)")
    void should_answerUnknownId404_when_reviewViewerOpensRealProvider() throws Exception {
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider realSalon = fixtures.salon(false);
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        String reviewClient = fixtures.clientToken(true);
        fixtures.publishFlags();
        UUID unknown = UUID.randomUUID();

        assertSameAsUnknown(get("/api/v1/masters/" + realMaster.masterId(), reviewClient),
                get("/api/v1/masters/" + unknown, reviewClient));
        assertSameAsUnknown(get("/api/v1/salons/" + realSalon.salonId(), reviewClient),
                get("/api/v1/salons/" + unknown, reviewClient));
        assertSameAsUnknown(get("/api/v1/masters/" + realSalon.masterId(), reviewClient),
                get("/api/v1/masters/" + unknown, reviewClient));
        assertSameAsUnknown(get(slotsUrl(realMaster.masterId(), realMaster.serviceId()), reviewClient),
                get(slotsUrl(unknown, realMaster.serviceId()), reviewClient));
        assertSameAsUnknown(get(daysUrl(realMaster.masterId(), realMaster.serviceId()), reviewClient),
                get(daysUrl(unknown, realMaster.serviceId()), reviewClient));
        assertSameResponseAsUnknown(get(daysUrl(realMaster.masterId(), null), reviewClient), get(daysUrl(unknown, null), reviewClient));

        assertThat(get("/api/v1/masters/" + reviewMaster.masterId(), reviewClient).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/api/v1/salons/" + reviewSalon.salonId(), reviewClient).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/api/v1/masters/" + reviewSalon.masterId(), reviewClient).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get(slotsUrl(reviewMaster.masterId(), reviewMaster.serviceId()), reviewClient).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("a review master reads its own profile (200); a real master reads its own profile (200)")
    void should_serveOwnProfile_when_providerReadsItself() throws Exception {
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        fixtures.publishFlags();

        ResponseEntity<String> review = get("/api/v1/masters/" + reviewMaster.masterId(), fx.tokenFor(reviewMaster.email()));
        ResponseEntity<String> real = get("/api/v1/masters/" + realMaster.masterId(), fx.tokenFor(realMaster.email()));

        assertThat(review.getStatusCode()).as(review.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(real.getStatusCode()).as(real.getBody()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("real <-> real: nothing flagged = profiles, slots and working-days all 200 and the same statements as with flagged providers elsewhere")
    void should_changeNothingForReal_when_noAccountIsFlagged() throws Exception {
        ReviewAccountFixtures.IndependentMaster master = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider salon = fixtures.salon(false);
        String realClient = fixtures.clientToken(false);
        fixtures.publishFlags();
        Statistics statistics = HibernateStatistics.enabledOn(emf);

        // Absolute pins: prepared-statement counts of the SAME reads measured on the pre-B590 commit 0a8109cc (B589,
        // no hiding code at all) with an identical fixture, warm-up call, cleared caches and Hibernate Statistics:
        // master profile 2, salon profile 3, slots 6 (+1 since B611: the master's calendar-notes read, one fixed SELECT, so 7). A real viewer must still cost exactly this, with nothing flagged
        // AND with review providers flagged elsewhere (the registry is memory-only: zero extra statements).
        assertThat(statementsOf("/api/v1/masters/" + master.masterId(), null, statistics)).isEqualTo(2);
        assertThat(statementsOf("/api/v1/salons/" + salon.salonId(), null, statistics)).isEqualTo(3);
        assertThat(statementsOf(slotsUrl(master.masterId(), master.serviceId()), realClient, statistics)).isEqualTo(7);
        assertThat(get("/api/v1/masters/" + master.masterId(), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/api/v1/salons/" + salon.salonId(), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get(daysUrl(master.masterId(), master.serviceId()), realClient).getStatusCode()).isEqualTo(HttpStatus.OK);

        fixtures.independentMaster(true);
        fixtures.salon(true);
        fixtures.publishFlags();

        assertThat(statementsOf("/api/v1/masters/" + master.masterId(), null, statistics)).isEqualTo(2);
        assertThat(statementsOf("/api/v1/salons/" + salon.salonId(), null, statistics)).isEqualTo(3);
        assertThat(statementsOf(slotsUrl(master.masterId(), master.serviceId()), realClient, statistics)).isEqualTo(7);
    }

    // ── audit-fix cycle 1 (S1/S2): HEAD, every public pattern carrying an id, /reviews/{reviewId} ────

    private static final UUID SERVICE_DEF_PLACEHOLDER = UUID.fromString("00000000-0000-0000-0000-00000000beef");

    /** Every public GET under /masters and /salons whose template carries {masterId} or {salonId} ({@code %s} = the id). */
    private static final java.util.List<String> MASTER_ID_READS = java.util.List.of(
            "/api/v1/masters/%s", "/api/v1/masters/%s/services", "/api/v1/masters/%s/reviews",
            "/api/v1/masters/%s/reviews/summary", "/api/v1/masters/%s/portfolio",
            "/api/v1/masters/%s/effective-schedule", "/api/v1/masters/%s/weekly-schedules",
            "/api/v1/masters/%s/overrides", "/api/v1/masters/%s/extra-hours");
    private static final java.util.List<String> SALON_ID_READS = java.util.List.of(
            "/api/v1/salons/%s", "/api/v1/salons/%s/masters", "/api/v1/salons/%s/services",
            "/api/v1/salons/%s/services/" + SERVICE_DEF_PLACEHOLDER + "/masters", "/api/v1/salons/%s/reviews",
            "/api/v1/salons/%s/reviews/summary", "/api/v1/salons/%s/portfolio", "/api/v1/masters/by-salon/%s");

    private ResponseEntity<String> head(String path, String tokenOrNull) {
        return restTemplate.exchange(path, HttpMethod.HEAD,
                tokenOrNull == null ? HttpEntity.EMPTY : new HttpEntity<>(fx.bearerHeaders(tokenOrNull)), String.class);
    }

    @Test
    @DisplayName("S1: HEAD on a hidden profile is the unknown-id answer (404), a real profile still 200 — GET and HEAD agree")
    void should_hideOnHead_exactlyLikeGet() throws Exception {
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        fixtures.publishFlags();
        String realClient = fixtures.clientToken(false);
        UUID unknown = UUID.randomUUID();

        // Authenticated HEAD reaches the GET handler: hidden == unknown (404), real 200.
        assertThat(head("/api/v1/masters/" + reviewMaster.masterId(), realClient).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(head("/api/v1/masters/" + unknown, realClient).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(head("/api/v1/salons/" + reviewSalon.salonId(), realClient).getStatusCode())
                .isEqualTo(head("/api/v1/salons/" + unknown, realClient).getStatusCode());
        assertThat(head("/api/v1/masters/" + realMaster.masterId(), realClient).getStatusCode()).isEqualTo(HttpStatus.OK);
        // Anonymous HEAD is not a permitted public read on these routes (401 for every id): hidden == unknown, no oracle.
        assertThat(head("/api/v1/masters/" + reviewMaster.masterId(), null).getStatusCode())
                .isEqualTo(head("/api/v1/masters/" + unknown, null).getStatusCode());
    }

    @Test
    @DisplayName("S2: every public read carrying {masterId}/{salonId} answers hidden == unknown for real viewers, and a real id is byte-unchanged")
    void should_hideEveryPublicReadCarryingAnId_andLeaveRealIdsUnchanged() throws Exception {
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider realSalon = fixtures.salon(false);
        String realClient = fixtures.clientToken(false);
        fixtures.publishFlags();
        java.util.Map<String, String> before = new java.util.LinkedHashMap<>();
        for (String pattern : MASTER_ID_READS) {
            before.put(pattern, snapshot(get(pattern.formatted(realMaster.masterId()), realClient)));
        }
        for (String pattern : SALON_ID_READS) {
            before.put(pattern, snapshot(get(pattern.formatted(realSalon.salonId()), realClient)));
        }

        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        fixtures.publishFlags();
        UUID unknown = UUID.randomUUID();

        for (String pattern : MASTER_ID_READS) {
            assertThat(snapshot(get(pattern.formatted(reviewMaster.masterId()), realClient))).as(pattern)
                    .isEqualTo(snapshot(get(pattern.formatted(unknown), realClient)));
            assertThat(snapshot(get(pattern.formatted(reviewMaster.masterId()), null))).as(pattern + " anon")
                    .isEqualTo(snapshot(get(pattern.formatted(unknown), null)));
            assertThat(snapshot(get(pattern.formatted(realMaster.masterId()), realClient))).as(pattern + " real")
                    .isEqualTo(before.get(pattern));
        }
        for (String pattern : SALON_ID_READS) {
            assertThat(snapshot(get(pattern.formatted(reviewSalon.salonId()), realClient))).as(pattern)
                    .isEqualTo(snapshot(get(pattern.formatted(unknown), realClient)));
            assertThat(snapshot(get(pattern.formatted(reviewSalon.salonId()), null))).as(pattern + " anon")
                    .isEqualTo(snapshot(get(pattern.formatted(unknown), null)));
            assertThat(snapshot(get(pattern.formatted(realSalon.salonId()), realClient))).as(pattern + " real")
                    .isEqualTo(before.get(pattern));
        }
    }

    @Test
    @DisplayName("S2: GET /reviews/{reviewId} of a review provider's review is the unknown-review 404 for real viewers; a real review is unchanged; review viewers see only review reviews")
    void should_hideReviewOfHiddenProvider_onReviewDetail() throws Exception {
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        UUID realReview = seedReview(realMaster);
        UUID reviewReview = seedReview(reviewMaster);
        String realClient = fixtures.clientToken(false);
        String reviewClient = fixtures.clientToken(true);
        fixtures.publishFlags();
        UUID unknown = UUID.randomUUID();

        assertThat(snapshot(get("/api/v1/reviews/" + reviewReview, realClient)))
                .isEqualTo(snapshot(get("/api/v1/reviews/" + unknown, realClient)));
        assertThat(snapshot(get("/api/v1/reviews/" + reviewReview, null)))
                .isEqualTo(snapshot(get("/api/v1/reviews/" + unknown, null)));
        assertThat(get("/api/v1/reviews/" + realReview, realClient).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/api/v1/reviews/" + realReview, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(snapshot(get("/api/v1/reviews/" + realReview, reviewClient)))
                .isEqualTo(snapshot(get("/api/v1/reviews/" + unknown, reviewClient)));
        assertThat(get("/api/v1/reviews/" + reviewReview, reviewClient).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private String snapshot(ResponseEntity<String> response) throws Exception {
        return response.getStatusCode().value() + " " + (response.getBody() == null || response.getBody().isBlank()
                ? "" : fixtures.body(response));
    }

    private UUID seedReview(ReviewAccountFixtures.IndependentMaster master) {
        UUID clientId = fx.createUser(fx.reviewTestEmail("rv"), "CLIENT", null);
        UUID bookingId = fx.seedBooking(clientId, master.masterId(), master.serviceId(), null, "COMPLETED", -3);
        UUID reviewId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO reviews (id, booking_id, client_id, master_id, salon_id, rating, "
                + "created_at, updated_at) VALUES (?, ?, ?, ?, NULL, 5, NOW(), NOW())",
                reviewId, bookingId, clientId, master.masterId());
        return reviewId;
    }

    private long statementsOf(String path, String token, Statistics statistics) {
        get(path, token); // warm-up: one-time first-use statements (not part of the per-request cost)
        clearCaches();
        long before = statistics.getPrepareStatementCount();
        ResponseEntity<String> response = get(path, token);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return statistics.getPrepareStatementCount() - before;
    }
}
