package com.beautica.search;

import com.beautica.search.service.StrictBookableResolver;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Phase 756 — the same filters for masters and salons")
class SalonSearchFilterParityIT extends AbstractSearchOrderIT {

    private static final String SHARED_SERVICE = "Стрижка";

    /** One master and one salon named {@code name} with the same rating and one same-priced service. */
    private void pair(String name, String rating, String salonRating, int reviewCount, Type type, String price) {
        offer(master(name, rating, reviewCount), type, price, SHARED_SERVICE);
        salonOffer(salon(name, salonRating, reviewCount), type, price, SHARED_SERVICE);
    }

    /** «Нуль» and «Порожня» are the two stored shapes of "no reviews" for a salon; a master only holds 0.00. */
    private void seedRatings() {
        pair("Нижче", "4.49", "4.49", 3, typeA(), "500.00");
        pair("Рівно", "4.50", "4.50", 3, typeA(), "500.00");
        pair("Нуль", "0.00", null, 0, typeA(), "500.00");
        pair("Порожня", "0.00", "0.00", 0, typeA(), "500.00");
    }

    private void assertBoth(String query, String... expected) {
        for (String base : List.of(MASTERS, SALONS)) {
            assertThat(names(base, query)).as(base + " " + query).containsExactlyInAnyOrder(expected);
        }
    }

    @Test
    void should_filterBothByRating_when_minRating() {
        seedRatings();
        List<String> others = List.of("size=20",
                "location.cityId=" + majorCityIdByName(CITY),
                "category=" + typeA().category(),
                "serviceTypeSlugs=" + typeA().slug(),
                "q=" + SHARED_SERVICE,
                "minPrice=400&maxPrice=600");

        for (String other : others) {
            assertBoth(other + "&minRating=4.5", "Рівно");
            assertBoth(other + "&minRating=0", "Нижче", "Рівно", "Нуль", "Порожня");
            assertBoth(other + "&minRating=0.01", "Нижче", "Рівно");
            assertBoth(other + "&minRating=4", "Нижче", "Рівно");
        }
    }

    /** With {@code minRating} the salon search runs the dynamic query, so every filter is proven on both. */
    @ParameterizedTest(name = "extra filter '{0}'")
    @ValueSource(strings = {"", "&minRating=1"})
    void should_filterBothAlike_when_eachOtherFilter(String extra) {
        UUID city = majorCityIdByName("Київ");
        UUID district = jdbcTemplate.queryForObject(
                "SELECT id FROM city_districts WHERE city_id = ? ORDER BY katotth_code LIMIT 1", UUID.class, city);
        pair("Дешева", "4.00", "4.00", 1, typeA(), "300.00");
        pair("Дорога", "4.00", "4.00", 1, typeOtherCategory(), "900.00");
        UUID master = master("Київська", "4.00", 1);
        offer(master, typeA(), "500.00", "Фарбування");
        UUID salon = salon("Київська", "4.00", 1);
        salonOffer(salon, typeA(), "500.00", "Фарбування");
        jdbcTemplate.update("UPDATE users SET city_id = ?, district_id = ? WHERE id = "
                + "(SELECT user_id FROM masters WHERE id = ?)", city, district, master);
        jdbcTemplate.update("UPDATE salons SET city_id = ?, district_id = ? WHERE id = ?", city, district, salon);

        assertBoth("q=Фарбування" + extra, "Київська");
        assertBoth("location.cityId=" + city + extra, "Київська");
        assertBoth("location.cityId=" + city + "&location.districtId=" + district + extra, "Київська");
        assertBoth("location.cityId=" + majorCityIdByName(CITY) + extra, "Дешева", "Дорога");
        assertBoth("category=" + typeA().category() + extra, "Дешева", "Київська");
        assertBoth("serviceTypeSlugs=" + typeOtherCategory().slug() + extra, "Дорога");
        assertBoth("minPrice=400" + extra, "Дорога", "Київська");
        assertBoth("maxPrice=400" + extra, "Дешева");
        assertBoth("minPrice=400&maxPrice=600" + extra, "Київська");

        // A neighbour in the same city, so the district has someone to leave out.
        UUID neighbourDistrict = jdbcTemplate.queryForObject(
                "SELECT id FROM city_districts WHERE city_id = ? ORDER BY katotth_code LIMIT 1 OFFSET 1",
                UUID.class, city);
        jdbcTemplate.update("UPDATE users SET city_id = ?, district_id = ? WHERE first_name = 'Дешева'",
                city, neighbourDistrict);
        jdbcTemplate.update("UPDATE salons SET city_id = ?, district_id = ? WHERE name = 'Дешева'",
                city, neighbourDistrict);
        clearCaches();

        assertBoth("location.cityId=" + city + extra, "Київська", "Дешева");
        assertBoth("location.cityId=" + city + "&location.districtId=" + district + extra, "Київська");
    }

    /** Own range 400–600 over a salon price of 400. */
    private UUID ownRangeSalon() {
        UUID id = salon("Анна", "4.00", 1);
        salonRangeOffer(id, typeA(), "400.00", "600.00");
        return id;
    }

    @Test
    void should_showSamePriceRange_when_serviceFilterIsAdded() throws Exception {
        UUID id = ownRangeSalon();

        for (String query : List.of("size=20", "serviceTypeSlugs=" + typeA().slug(), "minRating=0.01")) {
            JsonNode card = salonCard(SALONS + "?" + query, id);
            assertThat(card.path("priceMin").decimalValue()).as(query).isEqualByComparingTo("400");
            assertThat(card.path("priceMax").decimalValue()).as(query).isEqualByComparingTo("600");
        }
    }

    @Test
    void should_keepSalon_when_minPriceInsideOwnRange() {
        ownRangeSalon();

        for (String query : List.of("minPrice=500", "minPrice=500&serviceTypeSlugs=" + typeA().slug(),
                "minPrice=500&minRating=1")) {
            assertThat(names(SALONS, query)).as(query).containsExactly("Анна");
        }
    }

    @Test
    void should_countOnlyMatching_when_minRatingAndPaging() {
        seedRatings();

        for (String base : List.of(MASTERS, SALONS)) {
            // Out of range first (cold total memo: the probe), then page 0 and a later page.
            for (int number : new int[] {4, 0, 1}) {
                JsonNode page = page(base, "minRating=4&size=1&page=" + number);
                assertThat(page.path("totalElements").asLong()).as(base + " page " + number).isEqualTo(2);
                assertThat(page.path("data").size()).as(base + " page " + number).isEqualTo(number < 2 ? 1 : 0);
            }
        }
    }

    @Test
    void should_notShareCacheOrTotal_when_minRatingDiffers() {
        seedRatings();

        for (String base : List.of(MASTERS, SALONS)) {
            // Own cached page per value.
            assertThat(names(base, "minRating=4.5")).containsExactly("Рівно");
            assertThat(names(base, "minRating=4.0")).containsExactlyInAnyOrder("Нижче", "Рівно");
            assertThat(names(base, "size=20")).hasSize(4);
            // Own memoized total per value: the total of 4.5 (1) must not empty page 1 of 4.0.
            assertThat(page(base, "minRating=4.5&size=1&page=1").path("totalElements").asLong()).isEqualTo(1);
            JsonNode second = page(base, "minRating=4.0&size=1&page=1");
            assertThat(second.path("totalElements").asLong()).as(base).isEqualTo(2);
            assertThat(second.path("data").size()).as(base).isEqualTo(1);
        }
    }

    @Test
    void should_giveCandidatePlacesToMatchingSalons_when_minRating() {
        bulkProviders(true, StrictBookableResolver.CANDIDATE_CAP, "Анна", List.of(typeA()), List.of("100.00"));
        salonOffer(salon("Ярина", "4.50", 3), typeA(), "900.00");

        assertThat(names(SALONS, "minRating=4&sort=PRICE_ASC")).containsExactly("Ярина");
    }
}
