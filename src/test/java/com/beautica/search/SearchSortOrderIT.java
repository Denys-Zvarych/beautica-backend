package com.beautica.search;

import com.beautica.search.service.StrictBookableResolver;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Phase 756 — one sort order for masters and salons")
class SearchSortOrderIT extends AbstractSearchOrderIT {

    private static List<BigDecimal> cardPrices(JsonNode page, String field) {
        List<BigDecimal> prices = new ArrayList<>();
        page.path("data").forEach(card -> prices.add(
                card.path(field).isNull() ? null : card.path(field).decimalValue()));
        return prices;
    }

    private void assertMasterPriceOrder(String filter, String cheaper, String dearer) {
        for (String query : List.of(filter + "&sort=PRICE_ASC", filter + "&sort=PRICE_DESC")) {
            JsonNode page = page(MASTERS, query);
            assertThat(names(MASTERS, page)).as(query).containsExactlyElementsOf(
                    query.endsWith("ASC") ? List.of(cheaper, dearer) : List.of(dearer, cheaper));
        }
    }

    /** «Анна»: searched 700, something unrelated for 100. «Єва»: searched 450. */
    private void seedCheaperOtherService() {
        UUID anna = master("Анна", "5.00", 9);
        offer(anna, typeA(), "700.00");
        offer(anna, typeOtherCategory(), "100.00");
        offer(master("Єва", "4.00", 1), typeA(), "450.00");
    }

    @Test
    void should_orderMastersByPriceOfSearchedService_when_serviceFilter() {
        seedCheaperOtherService();

        assertMasterPriceOrder("serviceTypeSlugs=" + typeA().slug(), "Єва", "Анна");
    }

    @Test
    void should_orderMastersByPriceOfSearchedService_when_categoryFilter() {
        seedCheaperOtherService();

        assertMasterPriceOrder("category=" + typeA().category(), "Єва", "Анна");
    }

    @Test
    void should_orderMastersByPriceOfSearchedService_when_serviceAndCategoryFilter() {
        UUID anna = master("Анна", "5.00", 9);
        offer(anna, typeA(), "700.00");
        offer(anna, typeSameCategory(), "200.00");
        offer(master("Єва", "4.00", 1), typeA(), "450.00");
        String filter = "serviceTypeSlugs=" + typeA().slug() + "&category=" + typeA().category();

        assertMasterPriceOrder(filter, "Єва", "Анна");
        assertThat(cardPrices(page(MASTERS, filter + "&sort=PRICE_ASC"), "minEffectivePrice"))
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("450"), new BigDecimal("700"));
    }

    @Test
    void should_orderSalonsByLowestPrice_when_priceDesc() {
        UUID wide = salon("Анна", "5.00", 9);
        salonRangeOffer(wide, typeA(), "100.00", "3000.00");
        salonOffer(salon("Єва", "4.00", 1), typeA(), "500.00");

        for (String filter : List.of("size=20", "serviceTypeSlugs=" + typeA().slug())) {
            assertThat(names(SALONS, filter + "&sort=PRICE_DESC")).as(filter).containsExactly("Єва", "Анна");
            assertThat(names(SALONS, filter + "&sort=PRICE_ASC")).as(filter).containsExactly("Анна", "Єва");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PRICE_ASC", "PRICE_DESC"})
    void should_returnPricesInOrder_when_pagingWithServiceFilter(String sort) {
        List<UUID> seeded = new ArrayList<>();
        for (String price : List.of("300.00", "700.00", "450.00", "450.00", "900.00")) {
            UUID id = master("Анна", "4.00", 2);
            offer(id, typeA(), price);
            offer(id, typeOtherCategory(), "100.00");
            seeded.add(id);
        }
        String filter = "serviceTypeSlugs=" + typeA().slug() + "&sort=" + sort + "&size=1&page=";

        List<UUID> paged = new ArrayList<>();
        List<BigDecimal> prices = new ArrayList<>();
        for (int number = 0; number < seeded.size(); number++) {
            JsonNode page = page(MASTERS, filter + number);
            paged.addAll(ids(MASTERS, page));
            prices.addAll(cardPrices(page, "minEffectivePrice"));
        }

        assertThat(paged).containsExactlyInAnyOrderElementsOf(seeded);
        assertThat(prices).isSortedAccordingTo(
                sort.equals("PRICE_ASC") ? BigDecimal::compareTo : (a, b) -> b.compareTo(a));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PRICE_ASC", "PRICE_DESC"})
    void should_keepNoPriceLast(String sort) {
        offer(master("Анна", "4.00", 2), typeA(), "300.00");
        UUID unpriced = master("Єва", "5.00", 9);
        offer(unpriced, typeA(), "900.00");
        jdbcTemplate.update("UPDATE masters SET min_effective_price = NULL WHERE id = ?", unpriced);

        assertThat(names(MASTERS, "sort=" + sort)).containsExactly("Анна", "Єва");
    }

    @Test
    void should_breakMasterTies_when_ratingDescAndReviewsDesc() {
        offer(master("Анна", "4.50", 10), typeA(), "500.00");
        offer(master("Єва", "4.50", 20), typeA(), "500.00");
        offer(master("Ірис", "5.00", 10), typeA(), "500.00");
        offer(master("Яна", "0.00", 0), typeA(), "500.00");

        for (String filter : List.of("size=20", "serviceTypeSlugs=" + typeA().slug())) {
            assertThat(names(MASTERS, filter + "&sort=RATING_DESC")).as(filter)
                    .containsExactly("Ірис", "Єва", "Анна", "Яна");
            assertThat(names(MASTERS, filter + "&sort=REVIEWS_DESC")).as(filter)
                    .containsExactly("Єва", "Ірис", "Анна", "Яна");
        }
    }

    @Test
    void should_keepSameMasterCandidates_when_overCap() {
        // Every filler is cheaper than the target by the all-services price, dearer by the searched one.
        bulkProviders(false, StrictBookableResolver.CANDIDATE_CAP, "Яна",
                List.of(typeA(), typeOtherCategory()), List.of("900.00", "100.00"));
        offer(master("Мирослава", "4.00", 1), typeA(), "500.00");

        assertThat(names(MASTERS, "serviceTypeSlugs=" + typeA().slug() + "&sort=PRICE_ASC&size=1"))
                .containsExactly("Мирослава");
    }

    @Test
    void should_keepSameSalonCandidates_when_overCap() {
        // The only rated salon is last by name, so a name-ordered candidate query would drop it.
        bulkProviders(true, StrictBookableResolver.CANDIDATE_CAP, "Анна", List.of(typeA()), List.of("500.00"));
        salonOffer(salon("Ярина", "5.00", 3), typeA(), "500.00");

        assertThat(names(SALONS, "sort=RATING_DESC&size=1")).containsExactly("Ярина");
        assertThat(names(SALONS, "sort=REVIEWS_DESC&size=1&serviceTypeSlugs=" + typeA().slug()))
                .containsExactly("Ярина");
    }

    @Test
    void should_keepSameSalonPriceCandidates_when_overCap() {
        // Both targets are unrated and last by name: only a price-ordered candidate query keeps them.
        bulkProviders(true, StrictBookableResolver.CANDIDATE_CAP, "Анна", List.of(typeA()), List.of("500.00"));
        salonOffer(salon("Ярина", null, 0), typeA(), "100.00");
        salonOffer(salon("Яся", null, 0), typeA(), "900.00");

        assertThat(names(SALONS, "sort=PRICE_ASC&size=1")).containsExactly("Ярина");
        assertThat(names(SALONS, "sort=PRICE_DESC&size=1")).containsExactly("Яся");
    }
}
