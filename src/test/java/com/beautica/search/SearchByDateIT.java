package com.beautica.search;

import com.beautica.search.dto.MasterSearchRequest;
import com.beautica.search.dto.MasterSearchResult;
import com.beautica.search.dto.SalonSearchRequest;
import com.beautica.search.dto.SalonSearchResult;
import com.beautica.search.dto.SearchPeriod;
import com.beautica.search.dto.SearchSort;
import com.beautica.search.service.SearchService;
import com.beautica.support.BookableMasterSeeder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 757 D1 / SRCH-39 — a dated search lists only providers with a free time in the period for the searched
 * service.
 *
 * <p>Every provider is also free on {@link #LATER}, outside the searched period: search without dates lists all of
 * them, so only the period can hide one. In the period ({@link #D}, window 09:00-10:00) a {@link #FREE} service
 * fits and a {@link #BUSY} one does not.
 */
@DisplayName("Search by day or period — who is listed (SRCH-39)")
class SearchByDateIT extends AbstractFreeInPeriodIT {

    private static final LocalDate D = LocalDate.of(2027, 3, 8);
    private static final LocalDate LATER = D.plusDays(30);
    private static final int FREE = 30;
    private static final int BUSY = 120;

    enum Kind { MASTER, SALON }

    /** One service of a provider, in the order it is seeded: the i-th one gets the i-th service type. */
    private record Svc(int minutes, String category, String name, int price) {

        static Svc free() {
            return new Svc(FREE, null, null, 500);
        }

        static Svc busy() {
            return new Svc(BUSY, null, null, 500);
        }

        Svc in(String newCategory) {
            return new Svc(minutes, newCategory, name, price);
        }

        Svc named(String newName) {
            return new Svc(minutes, category, newName, price);
        }

        Svc priced(int newPrice) {
            return new Svc(minutes, category, name, newPrice);
        }
    }

    /** {@code id} is the listed provider (master or salon); {@code masterId} performs every service. */
    private record Provider(Kind kind, UUID id, UUID masterId, List<UUID> definitionIds) {
    }

    private record Filter(String q, String category, List<String> slugs, SearchSort sort,
                          Integer minPrice, Integer maxPrice, String minRating) {

        static final Filter NONE = new Filter(null, null, null, null, null, null, null);

        static Filter q(String q) {
            return new Filter(q, null, null, null, null, null, null);
        }

        static Filter category(String category) {
            return new Filter(null, category, null, null, null, null, null);
        }

        static Filter slugs(String... slugs) {
            return new Filter(null, null, List.of(slugs), null, null, null, null);
        }

        static Filter sorted(SearchSort sort) {
            return new Filter(null, null, null, sort, null, null, null);
        }

        static Filter price(Integer min, Integer max) {
            return new Filter(null, null, null, null, min, max, null);
        }

        static Filter rating(String min) {
            return new Filter(null, null, null, null, null, null, min);
        }

        Filter andCategory(String value) {
            return new Filter(q, value, slugs, sort, minPrice, maxPrice, minRating);
        }

        Filter andSlugs(String... values) {
            return new Filter(q, category, List.of(values), sort, minPrice, maxPrice, minRating);
        }
    }

    @Autowired
    private SearchService searchService;

    // ── D1, one test per row ────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("no service filter: any active service must be free")
    void should_requireAnyFreeService_when_noFilter(Kind kind) {
        Provider allBusy = provider(kind, "Allbusy", Svc.busy(), Svc.busy());
        Provider oneFree = provider(kind, "Onefree", Svc.busy(), Svc.free());

        assertListed(kind, Filter.NONE, List.of(oneFree), List.of(allBusy));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("serviceTypeSlugs: at least one of the chosen services must be free")
    void should_requireFreeChosenService_when_slugs(Kind kind) {
        Provider chosenBusy = provider(kind, "Chosenbusy", Svc.busy(), Svc.busy(), Svc.free());
        Provider secondChosenFree = provider(kind, "Secondfree", Svc.busy(), Svc.free());

        assertListed(kind, Filter.slugs(slug(chosenBusy, 0), slug(chosenBusy, 1)),
                List.of(secondChosenFree), List.of(chosenBusy));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("category: a service of that category must be free")
    void should_requireFreeServiceOfCategory_when_category(Kind kind) {
        String wanted = category(0);
        String other = category(1);
        Provider busyInCategory = provider(kind, "Catbusy", Svc.busy().in(wanted), Svc.free().in(other));
        Provider freeInCategory = provider(kind, "Catfree", Svc.free().in(wanted), Svc.busy().in(other));

        assertListed(kind, Filter.category(wanted), List.of(freeInCategory), List.of(busyInCategory));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("slugs and category: one and the same service must be chosen, of the category, and free")
    void should_requireOneServiceWithBoth_when_slugsAndCategory(Kind kind) {
        String wanted = category(0);
        String other = category(1);
        // chosen but other category: free. chosen and wanted: busy. wanted but not chosen: free.
        Provider split = provider(kind, "Split",
                Svc.free().in(other), Svc.busy().in(wanted), Svc.free().in(wanted));
        Provider both = provider(kind, "Both",
                Svc.busy().in(other), Svc.free().in(wanted), Svc.busy().in(wanted));

        assertListed(kind, Filter.category(wanted).andSlugs(slug(split, 0), slug(split, 1)),
                List.of(both), List.of(split));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("q matches a service name: the matching service must be free")
    void should_requireFreeMatchedService_when_queryMatchesServiceName(Kind kind) {
        Provider matchedBusy = provider(kind, "Plainone", Svc.busy().named("Zzmatch brows"), Svc.free());
        Provider matchedFree = provider(kind, "Plaintwo", Svc.free().named("Zzmatch lashes"), Svc.busy());

        assertListed(kind, Filter.q("zzmatch"), List.of(matchedFree), List.of(matchedBusy));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("SRCH-60: q with another apostrophe than the stored one — the matched service must be free")
    void should_requireFreeMatchedService_when_queryApostropheDiffers(Kind kind) {
        Provider matchedBusy = provider(kind, "Plainone", Svc.busy().named("Zz об\u02BCєм brows"), Svc.free());
        Provider matchedFree = provider(kind, "Plaintwo", Svc.free().named("Zz об\u2019єм lashes"), Svc.busy());

        assertListed(kind, Filter.q("об'єм"), List.of(matchedFree), List.of(matchedBusy));
        if (kind == Kind.SALON) {
            SalonSearchResult card = (SalonSearchResult) page(kind, Filter.q("об'єм"), true, 0, 20)
                    .getContent().get(0);
            assertThat(card.matchedServiceNames()).containsExactly("Zz об\u2019єм lashes");
            assertThat(card.priceMin()).isEqualByComparingTo("500");
            assertThat(card.priceMax()).isEqualByComparingTo("500");
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("q matches a category label: a service of that category must be free")
    void should_requireFreeServiceOfCategory_when_queryMatchesCategoryLabel(Kind kind) {
        String wanted = category(0);
        String other = category(1);
        String label = jdbcTemplate.queryForObject(
                "SELECT display_name FROM platform_categories WHERE name = ?", String.class, wanted);
        Provider busyInCategory = provider(kind, "Labelbusy", Svc.busy().in(wanted), Svc.free().in(other));
        Provider freeInCategory = provider(kind, "Labelfree", Svc.free().in(wanted), Svc.busy().in(other));

        assertListed(kind, Filter.q(label), List.of(freeInCategory), List.of(busyInCategory));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("q matches only the provider's name: any active service must be free")
    void should_requireAnyFreeService_when_queryMatchesProviderNameOnly(Kind kind) {
        Provider namedBusy = provider(kind, "Qqname busy", Svc.busy(), Svc.busy());
        Provider namedFree = provider(kind, "Qqname free", Svc.busy(), Svc.free());

        assertListed(kind, Filter.q("qqname"), List.of(namedFree), List.of(namedBusy));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("q with slugs: both conditions, each by its own free service")
    void should_requireBothConditionsEachFree_when_queryWithSlugs(Kind kind) {
        Provider each = provider(kind, "Eachfree", Svc.free(), Svc.free().named("Zzmatch each"));
        Provider queryBusy = provider(kind, "Querybusy", Svc.free(), Svc.busy().named("Zzmatch qbusy"));
        Provider slugBusy = provider(kind, "Slugbusy", Svc.busy(), Svc.free().named("Zzmatch sbusy"));

        assertListed(kind, Filter.q("zzmatch").andSlugs(slug(each, 0)),
                List.of(each), List.of(queryBusy, slugBusy));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("q with category: both conditions, each by its own free service")
    void should_requireBothConditionsEachFree_when_queryWithCategory(Kind kind) {
        String wanted = category(0);
        String other = category(1);
        Provider each = provider(kind, "Eachfree",
                Svc.free().in(wanted), Svc.free().in(other).named("Zzmatch each"));
        Provider queryBusy = provider(kind, "Querybusy",
                Svc.free().in(wanted), Svc.busy().in(other).named("Zzmatch qbusy"));
        Provider categoryBusy = provider(kind, "Catbusy",
                Svc.busy().in(wanted), Svc.free().in(other).named("Zzmatch cbusy"));

        assertListed(kind, Filter.q("zzmatch").andCategory(wanted),
                List.of(each), List.of(queryBusy, categoryBusy));
    }

    // ── salon negatives: who does NOT make a salon free ─────────────────────────────────────

    /** Master A performs service T1 but has no room for it; the salon needs somebody else to be free. */
    private record TwoMasterSalon(UUID salonId, UUID busyMaster, UUID freeMaster, UUID definitionId) {
    }

    private TwoMasterSalon twoMasterSalon(String name, boolean freeMasterDoesTheService) {
        UUID salonId = BookableMasterSeeder.insertSalon(jdbcTemplate, name);
        UUID busyMaster = BookableMasterSeeder.insertSalonMaster(jdbcTemplate, salonId);
        UUID definitionId = BookableMasterSeeder.assignNewSalonService(jdbcTemplate, salonId, busyMaster);
        duration(definitionId, FREE);
        window(busyMaster, D, "09:00", "09:15");
        window(busyMaster, LATER, "09:00", "18:00");
        UUID freeMaster = BookableMasterSeeder.insertSalonMaster(jdbcTemplate, salonId);
        if (freeMasterDoesTheService) {
            assign(freeMaster, definitionId);
        } else {
            duration(BookableMasterSeeder.assignNewSalonService(jdbcTemplate, salonId, freeMaster), FREE);
        }
        hours(freeMaster);
        return new TwoMasterSalon(salonId, busyMaster, freeMaster, definitionId);
    }

    @Test
    @DisplayName("salon: a free master who does not do the searched service does not count")
    void should_hideSalon_when_freeMasterDoesNotDoTheService() {
        TwoMasterSalon other = twoMasterSalon("Otherservice", false);
        TwoMasterSalon same = twoMasterSalon("Sameservice", true);
        String searched = slugOf(same.definitionId());

        List<UUID> listed = dated(Kind.SALON, Filter.slugs(searched), 0, 20);

        assertThat(listed).containsExactly(same.salonId());
        assertThat(undated(Kind.SALON, Filter.slugs(searched))).contains(other.salonId(), same.salonId());
    }

    @Test
    @DisplayName("salon: an inactive free master does not count")
    void should_hideSalon_when_freeMasterIsInactive() {
        TwoMasterSalon salon = twoMasterSalon("Inactive", true);
        assertThat(dated(Kind.SALON, Filter.NONE, 0, 20)).containsExactly(salon.salonId());

        jdbcTemplate.update("UPDATE masters SET is_active = false WHERE id = ?", salon.freeMaster());
        clearCaches();

        assertThat(dated(Kind.SALON, Filter.NONE, 0, 20)).isEmpty();
        assertThat(undated(Kind.SALON, Filter.NONE)).containsExactly(salon.salonId());
    }

    @Test
    @DisplayName("salon: a free master who has left the salon does not count, stale assignment or not")
    void should_hideSalon_when_freeMasterHasLeft() {
        TwoMasterSalon salon = twoMasterSalon("Leaver", true);
        UUID elsewhere = BookableMasterSeeder.insertSalon(jdbcTemplate, "Elsewhere");
        assertThat(dated(Kind.SALON, Filter.NONE, 0, 20)).containsExactly(salon.salonId());

        jdbcTemplate.update("UPDATE masters SET salon_id = ? WHERE id = ?", elsewhere, salon.freeMaster());
        jdbcTemplate.update("UPDATE users SET salon_id = ? WHERE id = "
                + "(SELECT user_id FROM masters WHERE id = ?)", elsewhere, salon.freeMaster());
        clearCaches();

        assertThat(dated(Kind.SALON, Filter.NONE, 0, 20)).isEmpty();
        assertThat(undated(Kind.SALON, Filter.NONE)).containsExactly(salon.salonId());
    }

    // ── names, matched names, price ─────────────────────────────────────────────────────────

    private Provider threeServiceProvider(Kind kind) {
        return provider(kind, "Carded",
                Svc.busy().named("Zzm cheap busy").priced(100),
                Svc.free().named("Zzm free").priced(500),
                Svc.busy().named("Zzm dear busy").priced(900));
    }

    @Test
    @DisplayName("master card: names and matched names leave out busy services; the price stays structural (SRCH-E07)")
    void should_leaveOutBusyNamesButKeepStructuralPrice_when_masterCard() {
        Provider master = threeServiceProvider(Kind.MASTER);
        List<Filter> filters = List.of(Filter.NONE,
                Filter.slugs(slug(master, 0), slug(master, 1), slug(master, 2)), Filter.q("zzm"));

        for (Filter filter : filters) {
            MasterSearchResult card = masterCards(filter, true).getContent().getFirst();
            MasterSearchResult undated = masterCards(filter, false).getContent().getFirst();

            assertThat(card.serviceNames()).as("%s", filter).containsExactly("Zzm free");
            assertThat(card.matchedServiceNames()).as("%s", filter)
                    .containsExactlyElementsOf(filter == Filter.NONE ? List.of() : List.of("Zzm free"));
            assertThat(card.minEffectivePrice()).as("%s", filter).isEqualByComparingTo("100");
            assertThat(card.priceMax()).as("%s", filter).isEqualByComparingTo(undated.priceMax());
            assertThat(undated.serviceNames()).as("control %s", filter).hasSize(3);
        }
    }

    @Test
    @DisplayName("salon card: names, matched names and the price band cover only free services")
    void should_leaveOutBusyNamesAndPrices_when_salonCard() {
        Provider salon = threeServiceProvider(Kind.SALON);
        // No filter runs the static salon query, slugs run the dynamic one.
        List<Filter> filters = List.of(Filter.NONE,
                Filter.slugs(slug(salon, 0), slug(salon, 1), slug(salon, 2)), Filter.q("zzm"));

        for (Filter filter : filters) {
            SalonSearchResult card = salonCards(filter, true).getContent().getFirst();
            SalonSearchResult undated = salonCards(filter, false).getContent().getFirst();

            assertThat(card.serviceNames()).as("%s", filter).containsExactly("Zzm free");
            assertThat(card.matchedServiceNames()).as("%s", filter)
                    .containsExactlyElementsOf(filter == Filter.NONE ? List.of() : List.of("Zzm free"));
            assertThat(card.priceMin()).as("%s", filter).isEqualByComparingTo("500");
            assertThat(card.priceMax()).as("%s", filter).isEqualByComparingTo("500");
            assertThat(undated.priceMin()).as("control %s", filter).isEqualByComparingTo("100");
            assertThat(undated.priceMax()).as("control %s", filter).isEqualByComparingTo("900");
        }
        assertThat(dated(Kind.SALON, Filter.price(800, null), 0, 20))
                .as("the only 900 service is busy in the period").isEmpty();
        assertThat(undated(Kind.SALON, Filter.price(800, null))).containsExactly(salon.id());
    }

    // ── filters, sorts, paging, totals ──────────────────────────────────────────────────────

    /** Four free providers with distinct price / rating / reviews and one busy one that beats them all. */
    private List<Provider> ranked(Kind kind) {
        Provider first = rankedProvider(kind, "Alpha", Svc.free().priced(100), "3.10", 40);
        Provider second = rankedProvider(kind, "Bravo", Svc.free().priced(200), "4.90", 10);
        Provider third = rankedProvider(kind, "Charlie", Svc.free().priced(300), "4.00", 30);
        Provider fourth = rankedProvider(kind, "Delta", Svc.free().priced(400), "4.50", 20);
        rankedProvider(kind, "Echo", Svc.busy().priced(50), "5.00", 99);
        return List.of(first, second, third, fourth);
    }

    private Provider rankedProvider(Kind kind, String name, Svc svc, String rating, int reviews) {
        Provider provider = provider(kind, name, svc);
        String table = kind == Kind.MASTER ? "masters" : "salons";
        jdbcTemplate.update("UPDATE " + table + " SET avg_rating = ?, review_count = ? WHERE id = ?",
                new BigDecimal(rating), reviews, provider.id());
        return provider;
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("every sort orders only the free ones")
    void should_sortOnlyFreeProviders_when_dated(Kind kind) {
        List<Provider> p = ranked(kind);
        UUID alpha = p.get(0).id();
        UUID bravo = p.get(1).id();
        UUID charlie = p.get(2).id();
        UUID delta = p.get(3).id();

        assertThat(dated(kind, Filter.sorted(SearchSort.PRICE_ASC), 0, 20))
                .containsExactly(alpha, bravo, charlie, delta);
        assertThat(dated(kind, Filter.sorted(SearchSort.PRICE_DESC), 0, 20))
                .containsExactly(delta, charlie, bravo, alpha);
        assertThat(dated(kind, Filter.sorted(SearchSort.RATING_DESC), 0, 20))
                .containsExactly(bravo, delta, charlie, alpha);
        assertThat(dated(kind, Filter.sorted(SearchSort.REVIEWS_DESC), 0, 20))
                .containsExactly(alpha, charlie, delta, bravo);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("price and minRating apply inside the period")
    void should_applyPriceAndRating_when_dated(Kind kind) {
        List<Provider> p = ranked(kind);

        assertThat(dated(kind, Filter.price(200, 300), 0, 20))
                .containsExactlyInAnyOrder(p.get(1).id(), p.get(2).id());
        assertThat(dated(kind, Filter.price(null, 100), 0, 20))
                .as("the cheaper 50 one is busy").containsExactly(p.get(0).id());
        assertThat(dated(kind, Filter.rating("4.5"), 0, 20))
                .as("the 5.0 one is busy").containsExactlyInAnyOrder(p.get(1).id(), p.get(3).id());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("totals are exact over pages, and a page out of range keeps the right total")
    void should_countOnlyFreeProviders_when_paged(Kind kind) {
        List<Provider> p = ranked(kind);
        Filter cheapestFirst = Filter.sorted(SearchSort.PRICE_ASC);

        Page<?> first = page(kind, cheapestFirst, true, 0, 2);
        Page<?> second = page(kind, cheapestFirst, true, 1, 2);
        Page<?> memoized = page(kind, cheapestFirst, true, 2, 2);
        clearCaches();
        Page<?> probed = page(kind, cheapestFirst, true, 7, 2);

        assertThat(ids(first)).containsExactly(p.get(0).id(), p.get(1).id());
        assertThat(ids(second)).containsExactly(p.get(2).id(), p.get(3).id());
        assertThat(List.of(first.getTotalElements(), second.getTotalElements()))
                .containsExactly(4L, 4L);
        assertThat(memoized.getContent()).isEmpty();
        assertThat(memoized.getTotalElements()).isEqualTo(4L);
        assertThat(probed.getContent()).isEmpty();
        assertThat(probed.getTotalElements()).isEqualTo(4L);
    }

    // ── against the real slot list ──────────────────────────────────────────────────────────

    private static final SearchPeriod THREE_DAYS = new SearchPeriod(D, D.plusDays(2));

    @Test
    @DisplayName("masters: the list equals what the real slot list says, provider by provider")
    void should_matchSlotList_when_checkedPerProvider_masters() {
        List<Pro> pros = new ArrayList<>();
        Pro untouched = slotPro(pros);
        hours(untouched, D, window("09:00", "10:00"));
        Pro booked = slotPro(pros);
        hours(booked, D, window("09:00", "10:00"));
        book(booked, kyiv(D, 9, 0));
        Pro halfBooked = slotPro(pros);
        hours(halfBooked, D, window("09:00", "11:00"));
        book(halfBooked, kyiv(D, 9, 0));
        Pro noted = slotPro(pros);
        hours(noted, D, window("09:00", "10:00"));
        note(noted, kyiv(D, 9, 0), kyiv(D, 10, 0));
        Pro dayOff = slotPro(pros);
        hours(dayOff, D, window("09:00", "10:00"));
        dayOff(dayOff, D);
        Pro tooLong = slotPro(pros);
        duration(tooLong, BUSY, 0);
        hours(tooLong, D, window("09:00", "10:00"));
        Pro lastDay = slotPro(pros);
        hours(lastDay, D.plusDays(2), window("09:00", "10:00"));
        Pro afterwards = slotPro(pros);
        hours(afterwards, D.plusDays(3), window("09:00", "10:00"));
        clearCaches();

        List<UUID> expected = pros.stream()
                .filter(pro -> slotListHasTime(pro, period(THREE_DAYS.from(), THREE_DAYS.to())))
                .map(Pro::masterId).toList();
        List<UUID> listed = ids(searchService.loadMastersInPeriod(
                masterRequest(Filter.NONE, 0, 20), THREE_DAYS, PageRequest.of(0, 20)));

        assertThat(expected).as("the fixture has listed and hidden ones")
                .contains(untouched.masterId(), halfBooked.masterId(), lastDay.masterId())
                .doesNotContain(booked.masterId(), noted.masterId(), dayOff.masterId(),
                        tooLong.masterId(), afterwards.masterId());
        assertThat(listed).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    @DisplayName("salons: a salon is listed exactly when the slot list of one of its masters has a time")
    void should_matchSlotList_when_checkedPerProvider_salons() {
        SlotSalon free = slotSalon("Freeone", 2);
        SlotSalon oneBooked = slotSalon("Onebooked", 2);
        SlotSalon allBooked = slotSalon("Allbooked", 2);
        SlotSalon noted = slotSalon("Noted", 1);
        book(oneBooked.masters().get(0), kyiv(D, 9, 0));
        allBooked.masters().forEach(master -> book(master, kyiv(D, 9, 0)));
        jdbcTemplate.update("INSERT INTO schedule_exceptions (id, master_id, date, kind, created_at) "
                        + "VALUES (?, ?, ?, 'DAY_OFF', NOW())",
                UUID.randomUUID(), noted.masters().get(0).masterId(), D.plusDays(1));
        jdbcTemplate.update("DELETE FROM schedule_exceptions WHERE master_id = ? AND date = ?",
                noted.masters().get(0).masterId(), D);
        clearCaches();

        List<UUID> expected = List.of(free, oneBooked, allBooked, noted).stream()
                .filter(salon -> salon.masters().stream()
                        .anyMatch(master -> slotListHasTime(master, period(THREE_DAYS.from(), THREE_DAYS.to()))))
                .map(SlotSalon::salonId).toList();
        List<UUID> listed = ids(searchService.loadSalonsInPeriod(
                salonRequest(Filter.NONE, 0, 20), THREE_DAYS, PageRequest.of(0, 20)));

        assertThat(expected).containsExactlyInAnyOrder(free.salonId(), oneBooked.salonId());
        assertThat(listed).containsExactlyInAnyOrderElementsOf(expected);
    }

    private record SlotSalon(UUID salonId, List<Pro> masters) {
    }

    private SlotSalon slotSalon(String name, int masterCount) {
        UUID salonId = BookableMasterSeeder.insertSalon(jdbcTemplate, name);
        List<Pro> masters = new ArrayList<>();
        UUID definitionId = null;
        for (int i = 0; i < masterCount; i++) {
            UUID masterId = BookableMasterSeeder.insertSalonMaster(jdbcTemplate, salonId);
            if (definitionId == null) {
                definitionId = BookableMasterSeeder.assignNewSalonService(jdbcTemplate, salonId, masterId);
            } else {
                assign(masterId, definitionId);
            }
            window(masterId, D, "09:00", "10:00");
            UUID userId = jdbcTemplate.queryForObject(
                    "SELECT user_id FROM masters WHERE id = ?", UUID.class, masterId);
            masters.add(new Pro(masterId, userId, assignmentOf(masterId, definitionId), definitionId));
        }
        return new SlotSalon(salonId, masters);
    }

    private Pro slotPro(List<Pro> pros) {
        Pro pro = pro();
        duration(pro, 60, 0);
        pros.add(pro);
        return pro;
    }

    // ── fixtures ────────────────────────────────────────────────────────────────────────────

    private Provider provider(Kind kind, String name, Svc... services) {
        UUID id;
        UUID masterId;
        List<UUID> definitions = new ArrayList<>();
        if (kind == Kind.MASTER) {
            masterId = BookableMasterSeeder.insertIndependentMaster(jdbcTemplate, name);
            id = masterId;
        } else {
            id = BookableMasterSeeder.insertSalon(jdbcTemplate, name);
            masterId = BookableMasterSeeder.insertSalonMaster(jdbcTemplate, id);
        }
        for (Svc svc : services) {
            UUID definitionId = kind == Kind.MASTER
                    ? BookableMasterSeeder.assignNewIndependentService(jdbcTemplate, masterId)
                    : BookableMasterSeeder.assignNewSalonService(jdbcTemplate, id, masterId);
            jdbcTemplate.update("UPDATE service_definitions SET base_duration_minutes = ?, category = ?, "
                            + "name = COALESCE(?, name), base_price = ? WHERE id = ?",
                    svc.minutes(), svc.category(), svc.name(), svc.price(), definitionId);
            definitions.add(definitionId);
        }
        if (kind == Kind.MASTER) {
            jdbcTemplate.update("UPDATE masters SET min_effective_price = ? WHERE id = ?",
                    java.util.Arrays.stream(services).mapToInt(Svc::price).min().orElseThrow(), masterId);
        }
        hours(masterId);
        return new Provider(kind, id, masterId, definitions);
    }

    /** One hour in the searched day, and a whole day outside it. */
    private void hours(UUID masterId) {
        window(masterId, D, "09:00", "10:00");
        window(masterId, LATER, "09:00", "18:00");
    }

    private void window(UUID masterId, LocalDate date, String from, String to) {
        BookableMasterSeeder.seedCustomHoursOverride(
                jdbcTemplate, masterId, date, LocalTime.parse(from), LocalTime.parse(to));
    }

    private void duration(UUID definitionId, int minutes) {
        jdbcTemplate.update("UPDATE service_definitions SET base_duration_minutes = ? WHERE id = ?",
                minutes, definitionId);
    }

    private void assign(UUID masterId, UUID definitionId) {
        jdbcTemplate.update("INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, "
                + "updated_at) VALUES (?, ?, ?, true, NOW(), NOW())", UUID.randomUUID(), masterId, definitionId);
    }

    private String slug(Provider provider, int index) {
        return slugOf(provider.definitionIds().get(index));
    }

    private String slugOf(UUID definitionId) {
        return jdbcTemplate.queryForObject("SELECT st.slug FROM service_types st "
                + "JOIN service_definitions sd ON sd.service_type_id = st.id WHERE sd.id = ?",
                String.class, definitionId);
    }

    private String category(int index) {
        return jdbcTemplate.queryForList("SELECT name FROM platform_categories WHERE active = TRUE "
                + "AND status = 'APPROVED' ORDER BY name", String.class).get(index);
    }

    // ── searching ───────────────────────────────────────────────────────────────────────────

    private void assertListed(Kind kind, Filter filter, List<Provider> listed, List<Provider> hidden) {
        clearCaches();
        List<UUID> all = new ArrayList<>(listed.stream().map(Provider::id).toList());
        all.addAll(hidden.stream().map(Provider::id).toList());

        assertThat(undated(kind, filter)).as("without dates everybody is listed")
                .containsExactlyInAnyOrderElementsOf(all);
        assertThat(dated(kind, filter, 0, 20)).as("in the period")
                .containsExactlyInAnyOrderElementsOf(listed.stream().map(Provider::id).toList());
    }

    private List<UUID> dated(Kind kind, Filter filter, int number, int size) {
        return ids(page(kind, filter, true, number, size));
    }

    private List<UUID> undated(Kind kind, Filter filter) {
        return ids(page(kind, filter, false, 0, 20));
    }

    private Page<?> page(Kind kind, Filter filter, boolean dated, int number, int size) {
        PageRequest pageable = PageRequest.of(number, size);
        SearchPeriod day = new SearchPeriod(D, D);
        if (kind == Kind.MASTER) {
            MasterSearchRequest request = masterRequest(filter, number, size);
            return dated ? searchService.loadMastersInPeriod(request, day, pageable)
                    : searchService.searchMasters(request, pageable);
        }
        SalonSearchRequest request = salonRequest(filter, number, size);
        return dated ? searchService.loadSalonsInPeriod(request, day, pageable)
                : searchService.searchSalons(request, pageable);
    }

    @SuppressWarnings("unchecked")
    private Page<MasterSearchResult> masterCards(Filter filter, boolean dated) {
        return (Page<MasterSearchResult>) page(Kind.MASTER, filter, dated, 0, 20);
    }

    @SuppressWarnings("unchecked")
    private Page<SalonSearchResult> salonCards(Filter filter, boolean dated) {
        return (Page<SalonSearchResult>) page(Kind.SALON, filter, dated, 0, 20);
    }

    private static BigDecimal decimal(Integer value) {
        return value == null ? null : BigDecimal.valueOf(value);
    }

    private static MasterSearchRequest masterRequest(Filter f, int number, int size) {
        return new MasterSearchRequest(null, f.q(), f.category(), f.sort(), decimal(f.minPrice()),
                decimal(f.maxPrice()), f.minRating() == null ? null : new BigDecimal(f.minRating()),
                number, size, f.slugs(), null, null);
    }

    private static SalonSearchRequest salonRequest(Filter f, int number, int size) {
        return new SalonSearchRequest(null, f.q(), f.category(), f.sort(), decimal(f.minPrice()),
                decimal(f.maxPrice()), f.minRating() == null ? null : new BigDecimal(f.minRating()),
                number, size, f.slugs(), null, null);
    }

    private static List<UUID> ids(Page<?> page) {
        return page.getContent().stream()
                .map(row -> row instanceof MasterSearchResult master
                        ? master.masterId()
                        : ((SalonSearchResult) row).salonId())
                .toList();
    }
}
