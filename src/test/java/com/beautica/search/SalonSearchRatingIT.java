package com.beautica.search;

import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.security.ReviewAccountRegistry;
import com.beautica.review.service.RatingRecalculationService;
import com.beautica.support.ReviewAccountFixtures;
import org.springframework.security.crypto.password.PasswordEncoder;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Phase 756 — salon rating in search")
class SalonSearchRatingIT extends AbstractSearchOrderIT {

    @Autowired private RatingRecalculationService ratingRecalculationService;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ReviewAccountRegistry registry;

    /** A bookable salon with one typeA service at {@code price}. */
    private UUID priced(String name, String rating, int reviewCount, String price) {
        UUID id = salon(name, rating, reviewCount);
        salonOffer(id, typeA(), price);
        return id;
    }

    private UUID rated(String name, String rating, int reviewCount) {
        return priced(name, rating, reviewCount, "500.00");
    }

    /** The queries that reach the same rows on the static path and on the dynamic one (slugs, category name). */
    private List<String> bothPaths() {
        return List.of("size=50", "size=50&serviceTypeSlugs=" + typeA().slug(),
                "size=50&q=" + typeA().categoryLabel());
    }

    @Test
    void should_returnRatingAndCount_when_salonHasReviews() throws Exception {
        UUID id = rated("Анна", "4.50", 12);

        for (String query : bothPaths()) {
            JsonNode card = salonCard(SALONS + "?" + query, id);
            assertThat(card.path("avgRating").decimalValue()).as(query).isEqualByComparingTo("4.50");
            assertThat(card.path("reviewCount").asInt()).as(query).isEqualTo(12);
        }
    }

    @Test
    void should_keepRatingAndCount_when_signedInClientFavouritedSalon() throws Exception {
        UUID id = rated("Анна", "4.50", 12);
        String token = new ReviewAccountFixtures(
                new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder),
                jdbcTemplate, objectMapper, registry).clientToken(false);
        jdbcTemplate.update("INSERT INTO favorites (client_id, target_type, target_id) "
                + "SELECT id, 'SALON', ? FROM users WHERE role = 'CLIENT'", id);
        salonCard(SALONS + "?size=50", id); // fills the shared cache: the signed-in card is a copy of it

        JsonNode card = card(SALONS + "?size=50", "salonId", id, token);

        assertThat(card.path("isFavorite").asBoolean()).isTrue();
        assertThat(card.path("avgRating").decimalValue()).isEqualByComparingTo("4.50");
        assertThat(card.path("reviewCount").asInt()).isEqualTo(12);
    }

    @Test
    void should_returnNullRating_when_noReviews() throws Exception {
        UUID never = rated("Анна", null, 0);
        UUID emptied = rated("Ірис", "0.00", 0);

        for (String query : bothPaths()) {
            for (UUID id : List.of(never, emptied)) {
                JsonNode card = salonCard(SALONS + "?" + query, id);
                assertThat(card.path("avgRating").isNull()).as(query).isTrue();
                assertThat(card.path("reviewCount").asInt()).as(query).isZero();
            }
        }
    }

    @Test
    void should_sortBothKindsOfNoReviewsByName_when_ratingDesc() {
        rated("Ірис", "0.00", 0);
        rated("Анна", null, 0);
        rated("Яна", "3.00", 1);

        for (String query : bothPaths()) {
            assertThat(names(SALONS, query)).as(query).containsExactly("Яна", "Анна", "Ірис");
        }
    }

    @Test
    void should_sortByRatingNullsLast_when_ratingDesc() {
        rated("Анна", "3.00", 9);
        rated("Єва", null, 0);
        rated("Ірис", "5.00", 1);
        rated("Яна", "4.00", 50);

        assertThat(names(SALONS, "sort=RATING_DESC")).containsExactly("Ірис", "Яна", "Анна", "Єва");
        assertThat(names(SALONS, "size=20")).containsExactly("Ірис", "Яна", "Анна", "Єва");
    }

    @Test
    void should_sortByReviewCount_when_reviewsDesc() {
        rated("Анна", "5.00", 2);
        rated("Єва", null, 0);
        rated("Ірис", "3.00", 40);
        rated("Яна", "4.00", 7);

        assertThat(names(SALONS, "sort=REVIEWS_DESC")).containsExactly("Ірис", "Яна", "Анна", "Єва");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RATING_DESC", "REVIEWS_DESC"})
    void should_useSameOrder_when_staticAndDynamicPath(String sort) {
        rated("Анна", "4.00", 3);
        rated("Єва", "4.00", 8);
        rated("Ірис", "5.00", 1);
        rated("Яна", "0.00", 0);
        rated("Богдана", null, 0);
        List<String> expected = sort.equals("RATING_DESC")
                ? List.of("Ірис", "Єва", "Анна", "Богдана", "Яна")
                : List.of("Єва", "Анна", "Ірис", "Богдана", "Яна");

        for (String query : bothPaths()) {
            assertThat(names(SALONS, query + "&sort=" + sort)).as(query).containsExactlyElementsOf(expected);
        }
    }

    @Test
    void should_breakTies_when_reviewsDesc() {
        UUID best = rated("Ірис", "5.00", 5);
        UUID lower = rated("Анна", "4.00", 5);
        UUID unrated = rated("Анна", null, 5);
        // Ukrainian order Анна < Єва < Ірис; code-point order would give Єва, Ірис, Анна.
        UUID anna = rated("Анна", null, 0);
        UUID iris = rated("Ірис", "0.00", 0);
        UUID yeva = rated("Єва", null, 0);
        List<UUID> twins = new ArrayList<>(List.of(rated("Яна", null, 0), rated("Яна", "0.00", 0)));
        twins.sort(java.util.Comparator.comparing(UUID::toString));

        for (String query : bothPaths()) {
            assertThat(ids(SALONS, page(SALONS, query + "&sort=REVIEWS_DESC"))).as(query)
                    .containsExactly(best, lower, unrated, anna, yeva, iris, twins.get(0), twins.get(1));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PRICE_ASC", "PRICE_DESC"})
    void should_orderEqualPricesByUkrainianName(String sort) {
        rated("Ірис", "5.00", 9);
        rated("Анна", null, 0);
        rated("Єва", "3.00", 1);

        for (String query : bothPaths()) {
            assertThat(names(SALONS, query + "&sort=" + sort)).as(query).containsExactly("Анна", "Єва", "Ірис");
        }
    }

    @Test
    void should_returnExactTotal_when_onAnyPage() {
        UUID city = majorCityIdByName("Київ");
        UUID district = jdbcTemplate.queryForObject(
                "SELECT id FROM city_districts WHERE city_id = ? ORDER BY katotth_code LIMIT 1", UUID.class, city);
        for (String name : List.of("Анна", "Єва", "Ірис")) {
            UUID id = rated(name, "4.00", 1);
            jdbcTemplate.update("UPDATE salons SET city_id = ?, district_id = ? WHERE id = ?", city, district, id);
        }
        List<String> places = List.of("", "location.cityId=" + city + "&",
                "location.cityId=" + city + "&location.districtId=" + district + "&");

        for (String place : places) {
            for (String price : List.of("", "minPrice=100&maxPrice=900&")) {
                String base = place + price + "size=2&page=";
                // Out of range first (cold total memo: the probe), then the pages that hold rows.
                for (int number : new int[] {3, 0, 1}) {
                    JsonNode page = page(SALONS, base + number);
                    assertThat(page.path("totalElements").asLong()).as(base + number).isEqualTo(3);
                    assertThat(page.path("data").size()).as(base + number).isEqualTo(number == 0 ? 2 : number == 1 ? 1 : 0);
                }
            }
        }
    }

    @Test
    void should_moveSalonDown_when_itsReviewIsHidden() throws Exception {
        UUID top = rated("Анна", null, 0);
        rated("Ірис", "4.00", 1);
        UUID reviewId = insertVisibleReview(top, 5);
        ratingRecalculationService.recalculateSalonRating(top);
        assertThat(names(SALONS, "sort=RATING_DESC")).containsExactly("Анна", "Ірис");

        jdbcTemplate.update("UPDATE reviews SET moderation_status = 'HIDDEN_PENDING' WHERE id = ?", reviewId);
        ratingRecalculationService.recalculateSalonRating(top);
        clearCaches();

        assertThat(names(SALONS, "sort=RATING_DESC")).containsExactly("Ірис", "Анна");
        JsonNode card = salonCard(SALONS + "?size=50", top);
        assertThat(card.path("avgRating").isNull()).isTrue();
        assertThat(card.path("reviewCount").asInt()).isZero();
    }

    private UUID insertVisibleReview(UUID salonId, int rating) {
        UUID clientId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                + "VALUES (?, ?, 'unused', 'CLIENT', true, true)", clientId, clientId + "@beautica.test");
        UUID masterId = salonMasterOf(salonId);
        UUID bookingId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO bookings (id, client_id, master_id, master_service_id, salon_id, status, "
                        + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                        + "buffer_minutes_at_booking, booking_source, created_at, updated_at) "
                        + "VALUES (?, ?, ?, (SELECT id FROM master_services WHERE master_id = ? LIMIT 1), ?, "
                        + "'COMPLETED', NOW() - interval '2 hours', NOW() - interval '1 hour', 500.00, 60, 0, "
                        + "'APP', NOW(), NOW())",
                bookingId, clientId, masterId, masterId, salonId);
        UUID reviewId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO reviews (id, booking_id, client_id, master_id, salon_id, rating, created_at, "
                        + "updated_at) VALUES (?, ?, ?, ?, ?, ?, NOW(), NOW())",
                reviewId, bookingId, clientId, masterId, salonId, rating);
        return reviewId;
    }

    @ParameterizedTest
    @ValueSource(strings = {"RATING_DESC", "REVIEWS_DESC"})
    void should_neitherRepeatNorSkip_when_pagingEqualRatings(String sort) {
        List<UUID> seeded = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            seeded.add(rated("Анна", "4.00", 2));
        }
        seeded.add(rated("Ірис", "4.00", 2));
        // Last by name, first by rating: an inner query that does not sort the same way serves it on the wrong page.
        seeded.add(rated("Ярина", "5.00", 2));
        // Inner-only ordering would pick the right page rows by accident on a tiny table: compare whole pages.
        List<UUID> whole = ids(SALONS, page(SALONS, "size=50&sort=" + sort));

        for (String filter : List.of("", "serviceTypeSlugs=" + typeA().slug() + "&")) {
            List<UUID> paged = new ArrayList<>();
            for (int number = 0; number < seeded.size(); number++) {
                paged.addAll(ids(SALONS, page(SALONS, filter + "size=1&page=" + number + "&sort=" + sort)));
            }
            assertThat(paged).as(filter).containsExactlyElementsOf(whole).containsExactlyInAnyOrderElementsOf(seeded);
        }
    }
}
