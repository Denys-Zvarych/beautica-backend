package com.beautica.search;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.beautica.search.dto.SearchSort;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 756 D5 — the app joins the two answers by the values on the cards. Over all pages, each endpoint must
 * serve its cards in that one order, with the same values for the same offer.
 */
@DisplayName("Phase 756 — both answers can be joined into one list")
class SearchJoinedListIT extends AbstractSearchOrderIT {

    /** What the app compares. {@code rating} null = no reviews. */
    private record Card(Double price, Double rating, int count) {
    }

    private static Comparator<Card> appOrder(SearchSort sort) {
        Comparator<Card> rating = Comparator.comparing(Card::rating, Comparator.nullsLast(Comparator.reverseOrder()));
        Comparator<Card> count = Comparator.comparing(Card::count, Comparator.reverseOrder());
        return switch (sort) {
            case PRICE_ASC -> Comparator.comparing(Card::price, Comparator.nullsLast(Comparator.naturalOrder()));
            case PRICE_DESC -> Comparator.comparing(Card::price, Comparator.nullsLast(Comparator.reverseOrder()));
            case RATING_DESC -> rating.thenComparing(count);
            case REVIEWS_DESC -> count.thenComparing(rating);
        };
    }

    /** One offer as both kinds: a master and a salon with the same rating and the same services. */
    private void pair(List<UUID> masters, List<UUID> salons, String name, String rating, String salonRating,
            int count, String price, Type extraType, String extraPrice) {
        UUID master = master(name, rating, count);
        UUID salon = salon(name, salonRating, count);
        offer(master, typeA(), price);
        salonOffer(salon, typeA(), price);
        if (extraType != null) {
            offer(master, extraType, extraPrice);
            salonOffer(salon, extraType, extraPrice);
        }
        masters.add(master);
        salons.add(salon);
    }

    private static List<Card> cards(Double[] prices, Double[] ratings, int[] counts) {
        List<Card> cards = new ArrayList<>();
        for (int i = 0; i < prices.length; i++) {
            cards.add(new Card(prices[i], ratings[i], counts[i]));
        }
        return cards;
    }

    @ParameterizedTest
    @EnumSource(SearchSort.class)
    void should_serveEveryPageInTheJoinedOrder_when_eachFilter(SearchSort sort) {
        List<UUID> masters = new ArrayList<>();
        List<UUID> salons = new ArrayList<>();
        pair(masters, salons, "Анна", "4.50", "4.50", 2, "700.00", typeOtherCategory(), "100.00");
        pair(masters, salons, "Богдана", "4.50", "4.50", 9, "450.00", null, null);
        pair(masters, salons, "Віра", "5.00", "5.00", 1, "450.00", null, null);
        pair(masters, salons, "Галина", "0.00", null, 0, "900.00", typeSameCategory(), "200.00");
        pair(masters, salons, "Дарина", "0.00", "0.00", 0, "600.00", null, null);
        Double[] ratings = {4.5, 4.5, 5.0, null, null};
        int[] counts = {2, 9, 1, 0, 0};
        List<Card> all = cards(new Double[] {100.0, 450.0, 450.0, 200.0, 600.0}, ratings, counts);
        List<Card> bySlug = cards(new Double[] {700.0, 450.0, 450.0, 900.0, 600.0}, ratings, counts);
        List<Card> byCategory = cards(new Double[] {700.0, 450.0, 450.0, 200.0, 600.0}, ratings, counts);
        String slug = "serviceTypeSlugs=" + typeA().slug();

        assertJoinable(sort, "", all, masters, salons);
        assertJoinable(sort, slug, bySlug, masters, salons);
        assertJoinable(sort, "category=" + typeA().category(), byCategory, masters, salons);
        assertJoinable(sort, "minRating=4", all.subList(0, 3), masters.subList(0, 3), salons.subList(0, 3));
        assertJoinable(sort, slug + "&minRating=4", bySlug.subList(0, 3), masters.subList(0, 3),
                salons.subList(0, 3));
    }

    private void assertJoinable(SearchSort sort, String filter, List<Card> offers, List<UUID> masters,
            List<UUID> salons) {
        for (String base : List.of(MASTERS, SALONS)) {
            String query = filter + "&sort=" + sort + "&size=2&page=";
            List<Card> served = new ArrayList<>();
            List<UUID> servedIds = new ArrayList<>();
            for (int number = 0; number * 2 < offers.size(); number++) {
                JsonNode page = page(base, query + number);
                servedIds.addAll(ids(base, page));
                page.path("data").forEach(card -> served.add(new Card(
                        number(card.path(base.equals(SALONS) ? "priceMin" : "minEffectivePrice")),
                        number(card.path("avgRating")), card.path("reviewCount").asInt())));
            }
            // Offers the app cannot tell apart may come in either order.
            assertThat(served).as(base + " " + query).isSortedAccordingTo(appOrder(sort))
                    .containsExactlyInAnyOrderElementsOf(offers);
            assertThat(servedIds).as(base + " " + query)
                    .containsExactlyInAnyOrderElementsOf(base.equals(MASTERS) ? masters : salons);
        }
    }

    private static Double number(JsonNode value) {
        return value.isNull() || value.isMissingNode() ? null : value.asDouble();
    }
}
