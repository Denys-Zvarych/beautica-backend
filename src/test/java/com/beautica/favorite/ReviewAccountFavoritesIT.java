package com.beautica.favorite;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.security.ReviewAccountRegistry;
import com.beautica.support.ReviewAccountFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B590 (audit S3) — favourites across the review wall. A client cannot favourite a provider on the other side (the add
 * answers exactly like an unknown id), an existing cross-side favourite stops being listed, a review client favouriting a
 * review provider keeps working (the «Beautica Demo» setup), and real<->real is unchanged.
 */
@DisplayName("B590 — favourites across the review wall (S3)")
class ReviewAccountFavoritesIT extends AbstractIntegrationTest {

    private static final String FAVORITES_URL = "/api/v1/favorites";

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ReviewAccountRegistry registry;

    private ReviewAccountFixtures fixtures;
    private BookingTestFixtures fx;

    @BeforeEach
    void setUp() {
        fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        fixtures = new ReviewAccountFixtures(fx, jdbcTemplate, objectMapper, registry);
        fixtures.clearFlags();
    }

    @AfterEach
    void tearDown() {
        fixtures.clearFlags();
    }

    private ResponseEntity<String> add(String token, String targetType, UUID targetId) {
        return restTemplate.exchange(FAVORITES_URL, HttpMethod.POST, new HttpEntity<>(
                "{\"targetType\":\"" + targetType + "\",\"targetId\":\"" + targetId + "\"}", fx.bearerHeaders(token)),
                String.class);
    }

    private String list(String token, String arm) {
        ResponseEntity<String> response = restTemplate.exchange(FAVORITES_URL + "/" + arm, HttpMethod.GET,
                new HttpEntity<>(fx.bearerHeaders(token)), String.class);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private UUID serviceDefOf(UUID masterServiceId) {
        return jdbcTemplate.queryForObject("SELECT service_def_id FROM master_services WHERE id = ?", UUID.class,
                masterServiceId);
    }

    private void assertSameAsUnknown(ResponseEntity<String> hidden, ResponseEntity<String> unknown) throws Exception {
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(hidden.getStatusCode()).as(hidden.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(fixtures.body(hidden)).isEqualTo(fixtures.body(unknown));
    }

    private void insertFavorite(UUID clientId, String type, UUID targetId) {
        jdbcTemplate.update("INSERT INTO favorites (id, client_id, target_type, target_id, created_at) "
                + "VALUES (?, ?, ?, ?, NOW())", UUID.randomUUID(), clientId, type, targetId);
    }

    @Test
    @DisplayName("a real client cannot favourite a review provider: every arm answers the unknown-id 404; a real provider still 200")
    void should_answerUnknownId_when_realClientFavouritesReviewProvider() throws Exception {
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        fixtures.publishFlags();
        String realClient = fixtures.clientToken(false);
        UUID unknown = UUID.randomUUID();

        assertSameAsUnknown(add(realClient, "MASTER", reviewMaster.masterId()), add(realClient, "MASTER", unknown));
        assertSameAsUnknown(add(realClient, "MASTER", reviewSalon.masterId()), add(realClient, "MASTER", unknown));
        assertSameAsUnknown(add(realClient, "SALON", reviewSalon.salonId()), add(realClient, "SALON", unknown));
        assertSameAsUnknown(add(realClient, "SERVICE", reviewMaster.serviceId()), add(realClient, "SERVICE", unknown));
        assertSameAsUnknown(add(realClient, "SALON_SERVICE", serviceDefOf(reviewSalon.serviceId())),
                add(realClient, "SALON_SERVICE", unknown));
        assertThat(add(realClient, "MASTER", realMaster.masterId()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(add(realClient, "SERVICE", realMaster.serviceId()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("a review client cannot favourite a real provider (unknown-id 404), and favouriting a review provider works and lists")
    void should_workOnlyOnItsOwnSide_when_reviewClientFavourites() throws Exception {
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider realSalon = fixtures.salon(false);
        String reviewClient = fixtures.clientToken(true);
        fixtures.publishFlags();
        UUID unknown = UUID.randomUUID();

        assertSameAsUnknown(add(reviewClient, "MASTER", realMaster.masterId()), add(reviewClient, "MASTER", unknown));
        assertSameAsUnknown(add(reviewClient, "SALON", realSalon.salonId()), add(reviewClient, "SALON", unknown));
        assertSameAsUnknown(add(reviewClient, "SERVICE", realMaster.serviceId()), add(reviewClient, "SERVICE", unknown));

        assertThat(add(reviewClient, "MASTER", reviewMaster.masterId()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(add(reviewClient, "SALON", reviewSalon.salonId()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(add(reviewClient, "SERVICE", reviewMaster.serviceId()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(list(reviewClient, "masters")).contains(reviewMaster.masterId().toString());
        assertThat(list(reviewClient, "salons")).contains(reviewSalon.salonId().toString());
        assertThat(list(reviewClient, "services")).contains(reviewMaster.serviceId().toString());
    }

    @Test
    @DisplayName("existing cross-side favourites stop being listed on all three arms; same-side ones stay; unflagged = both listed")
    void should_notListCrossSideFavourites_when_wallIsUp() throws Exception {
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider realSalon = fixtures.salon(false);
        String realClient = fixtures.clientToken(false);
        String reviewClient = fixtures.clientToken(true);
        UUID realClientId = tokenUserId(realClient);
        UUID reviewClientId = tokenUserId(reviewClient);
        for (UUID client : new UUID[]{realClientId, reviewClientId}) {
            insertFavorite(client, "MASTER", realMaster.masterId());
            insertFavorite(client, "MASTER", reviewMaster.masterId());
            insertFavorite(client, "SALON", realSalon.salonId());
            insertFavorite(client, "SALON", reviewSalon.salonId());
            insertFavorite(client, "SERVICE", realMaster.serviceId());
            insertFavorite(client, "SERVICE", reviewMaster.serviceId());
        }
        // Wall down first: this is the pre-B590 answer, every favourite listed.
        String realMastersBefore = list(realClient, "masters");
        assertThat(realMastersBefore).contains(realMaster.masterId().toString(), reviewMaster.masterId().toString());

        fixtures.publishFlags();

        String realMasters = list(realClient, "masters");
        assertThat(realMasters).contains(realMaster.masterId().toString()).doesNotContain(reviewMaster.masterId().toString());
        assertThat(list(realClient, "salons")).contains(realSalon.salonId().toString())
                .doesNotContain(reviewSalon.salonId().toString());
        assertThat(list(realClient, "services")).contains(realMaster.serviceId().toString())
                .doesNotContain(reviewMaster.serviceId().toString());
        assertThat(list(reviewClient, "masters")).contains(reviewMaster.masterId().toString())
                .doesNotContain(realMaster.masterId().toString());
        assertThat(list(reviewClient, "salons")).contains(reviewSalon.salonId().toString())
                .doesNotContain(realSalon.salonId().toString());
        assertThat(list(reviewClient, "services")).contains(reviewMaster.serviceId().toString())
                .doesNotContain(realMaster.serviceId().toString());
        // The page total follows the filter (the count query is side-filtered too).
        assertThat(realMasters).contains("\"totalElements\":1");
    }

    private UUID tokenUserId(String token) {
        String payload = new String(java.util.Base64.getUrlDecoder().decode(token.split("\\.")[1]),
                java.nio.charset.StandardCharsets.UTF_8);
        try {
            return UUID.fromString(objectMapper.readTree(payload).get("sub").asText());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
