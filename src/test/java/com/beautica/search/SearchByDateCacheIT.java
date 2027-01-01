package com.beautica.search;

import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.common.cache.IncompletePage;
import com.beautica.common.repository.ConnectionPoolProbe;
import com.beautica.common.security.ReviewAccountRegistry;
import com.beautica.common.security.ReviewViewerSide;
import com.beautica.master.service.MasterService;
import com.beautica.salon.service.SalonService;
import com.beautica.search.dto.MasterSearchRequest;
import com.beautica.search.dto.MasterSearchResult;
import com.beautica.search.dto.SalonSearchRequest;
import com.beautica.search.dto.SalonSearchResult;
import com.beautica.search.dto.SearchPeriod;
import com.beautica.search.service.DatedSearchGate;
import com.beautica.search.service.DatedSearchRefusals;
import com.beautica.search.service.DatedSearchService;
import com.beautica.search.service.SearchCacheNames;
import com.beautica.search.service.SearchService;
import com.beautica.service.service.ServiceCatalogService;
import com.beautica.support.BookableMasterSeeder;
import com.beautica.support.ClientIpHeaders;
import com.github.benmanes.caffeine.cache.Cache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Phase 757 D7 — the dated caches: apart from every other cache, apart per period and viewer side, never reachable
 * from the undated methods, incomplete pages kept 1 s. Page time is the fake ticker of {@code SearchIncompletePageIT}.
 */
@Import(SearchIncompletePageIT.PageTickerConfig.class)
@DisplayName("Search by day or period — caches (phase 757 D7)")
class SearchByDateCacheIT extends AbstractFreeInPeriodIT {

    private static final LocalDate D = LocalDate.of(2027, 3, 8);
    private static final SearchPeriod DAY = new SearchPeriod(D, D);
    private static final SearchPeriod NEXT_DAY = new SearchPeriod(D.plusDays(1), D.plusDays(1));
    private static final Duration ONE_MILLI = Duration.ofMillis(1);

    enum Surface { MASTERS, SALONS }

    @Autowired
    private DatedSearchService datedSearchService;

    @Autowired
    private SearchService searchService;

    @Autowired
    private DatedSearchGate gate;

    @Autowired
    private SearchIncompletePageIT.FakeTicker ticker;

    @Autowired
    private ConnectionPoolProbe probe;

    @Autowired
    private ReviewViewerSide viewerSide;

    @Autowired
    private ReviewAccountRegistry reviewRegistry;

    @Autowired
    private MasterService masterService;

    @Autowired
    private SalonService salonService;

    @Autowired
    private ServiceCatalogService serviceCatalogService;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TestRestTemplate http;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<DatedSearchGate.Permit> permits = new ArrayList<>();

    @AfterEach
    void release() throws Exception {
        permits.forEach(DatedSearchGate.Permit::close);
        pool.shutdownNow();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        SecurityContextHolder.clearContext();
        jdbcTemplate.update("UPDATE users SET is_review_account = false WHERE is_review_account");
        reviewRegistry.refresh();
    }

    // ── fixtures ────────────────────────────────────────────────────────────────────────────

    private record Seeded(UUID id, UUID masterId) {
    }

    /** A provider whose only free time is 09:00-12:00 on each of {@code days}. */
    private Seeded seed(Surface surface, String name, LocalDate... days) {
        UUID id;
        UUID masterId;
        if (surface == Surface.MASTERS) {
            masterId = BookableMasterSeeder.insertIndependentMaster(jdbcTemplate, name);
            BookableMasterSeeder.assignNewIndependentService(jdbcTemplate, masterId);
            id = masterId;
        } else {
            id = BookableMasterSeeder.insertSalon(jdbcTemplate, name);
            masterId = BookableMasterSeeder.insertSalonMaster(jdbcTemplate, id);
            BookableMasterSeeder.assignNewSalonService(jdbcTemplate, id, masterId);
        }
        for (LocalDate day : days) {
            BookableMasterSeeder.seedCustomHoursOverride(
                    jdbcTemplate, masterId, day, LocalTime.of(9, 0), LocalTime.of(12, 0));
        }
        return new Seeded(id, masterId);
    }

    private static MasterSearchRequest masterRequest(String q, int page, int size, List<String> slugs) {
        return new MasterSearchRequest(null, q, null, null, null, null, null, page, size, slugs, null, null);
    }

    private static SalonSearchRequest salonRequest(String q, int page, int size, List<String> slugs) {
        return new SalonSearchRequest(null, q, null, null, null, null, null, page, size, slugs, null, null);
    }

    private Page<?> dated(Surface surface, SearchPeriod period, int number, int size) {
        return dated(surface, period, number, size, null, UUID.randomUUID());
    }

    private Page<?> dated(Surface surface, SearchPeriod period, int number, int size, List<String> slugs,
                          UUID account) {
        PageRequest pageable = PageRequest.of(number, size);
        return surface == Surface.MASTERS
                ? datedSearchService.searchMasters(masterRequest(null, number, size, slugs), period, pageable, account)
                : datedSearchService.searchSalons(salonRequest(null, number, size, slugs), period, pageable, account);
    }

    private static List<UUID> ids(Page<?> page) {
        return page.getContent().stream()
                .map(row -> row instanceof MasterSearchResult master
                        ? master.masterId()
                        : ((SalonSearchResult) row).salonId())
                .toList();
    }

    private static String pages(Surface surface) {
        return surface == Surface.MASTERS ? SearchCacheNames.MASTERS_DATED : SearchCacheNames.SALONS_DATED;
    }

    private static String totals(Surface surface) {
        return surface == Surface.MASTERS
                ? SearchCacheNames.MASTERS_DATED_TOTAL : SearchCacheNames.SALONS_DATED_TOTAL;
    }

    private static List<String> datedCaches() {
        return List.of(SearchCacheNames.MASTERS_DATED, SearchCacheNames.SALONS_DATED,
                SearchCacheNames.MASTERS_DATED_TOTAL, SearchCacheNames.SALONS_DATED_TOTAL);
    }

    @SuppressWarnings("unchecked")
    private Cache<Object, Object> nativeCache(String name) {
        return ((CaffeineCache) caches.getCache(name)).getNativeCache();
    }

    private Map<Object, Object> entries(String name) {
        nativeCache(name).cleanUp();
        return Map.copyOf(nativeCache(name).asMap());
    }

    private void signIn(UUID userId) {
        var token = new UsernamePasswordAuthenticationToken(
                "by-date-it", null, List.of(new SimpleGrantedAuthority("ROLE_" + Role.CLIENT.name())));
        token.setDetails(userId);
        SecurityContextHolder.getContext().setAuthentication(token);
    }

    // ── separation ──────────────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(Surface.class)
    @DisplayName("two periods share neither pages nor totals")
    void should_shareNothing_when_periodsDiffer(Surface surface) {
        Seeded onlyFirstDay = seed(surface, "Alpha", D);
        List<UUID> secondDay = List.of(seed(surface, "Bravo", D.plusDays(1)).id(),
                seed(surface, "Charlie", D.plusDays(1)).id(), seed(surface, "Delta", D.plusDays(1)).id());

        Page<?> first = dated(surface, DAY, 0, 1);
        // Page 1 of the other period: a total memoised for the first period (1) would answer it empty.
        Page<?> otherPageOne = dated(surface, NEXT_DAY, 1, 1);
        Page<?> otherPageZero = dated(surface, NEXT_DAY, 0, 20);

        assertThat(ids(first)).containsExactly(onlyFirstDay.id());
        assertThat(first.getTotalElements()).isEqualTo(1);
        assertThat(otherPageOne.getContent()).hasSize(1);
        assertThat(otherPageOne.getTotalElements()).isEqualTo(3);
        assertThat(ids(otherPageZero)).containsExactlyInAnyOrderElementsOf(secondDay);
        assertThat(entries(totals(surface)).values()).containsExactlyInAnyOrder(1L, 3L);
        assertThat(entries(pages(surface))).hasSize(3);
    }

    @Test
    @DisplayName("salons on the dynamic (slug) path keep the days in the total key too")
    void should_shareNoTotal_when_periodsDifferOnDynamicSalonPath() {
        Seeded onlyFirstDay = seed(Surface.SALONS, "Alpha", D);
        seed(Surface.SALONS, "Bravo", D.plusDays(1));
        seed(Surface.SALONS, "Charlie", D.plusDays(1));
        List<String> slugs = jdbcTemplate.queryForList("SELECT st.slug FROM service_types st "
                + "JOIN service_definitions sd ON sd.service_type_id = st.id WHERE sd.owner_id = ?",
                String.class, onlyFirstDay.id());

        Page<?> first = dated(Surface.SALONS, DAY, 0, 1, slugs, UUID.randomUUID());
        Page<?> other = dated(Surface.SALONS, NEXT_DAY, 1, 1, slugs, UUID.randomUUID());

        assertThat(first.getTotalElements()).isEqualTo(1);
        assertThat(other.getContent()).hasSize(1);
        assertThat(other.getTotalElements()).isEqualTo(2);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @DisplayName("the review side and the real side share nothing")
    void should_shareNothing_when_viewerSidesDiffer(Surface surface) {
        Seeded real = seed(surface, "Realone", D);
        Seeded real2 = seed(surface, "Realtwo", D);
        Seeded review = seed(surface, "Reviewone", D);
        String flag = surface == Surface.MASTERS
                ? "UPDATE users SET is_review_account = true WHERE id = (SELECT user_id FROM masters WHERE id = ?)"
                : "UPDATE users SET is_review_account = true WHERE id = (SELECT owner_id FROM salons WHERE id = ?)";
        jdbcTemplate.update(flag, review.id());
        UUID reviewClient = client();
        jdbcTemplate.update("UPDATE users SET is_review_account = true WHERE id = ?", reviewClient);
        reviewRegistry.refresh();

        signIn(reviewClient);
        Page<?> reviewPage = dated(surface, DAY, 0, 1);
        signIn(client());
        Page<?> realPage = dated(surface, DAY, 0, 1);
        Page<?> realSecond = dated(surface, DAY, 1, 1);
        signIn(reviewClient);
        Page<?> reviewAgain = dated(surface, DAY, 0, 1);

        assertThat(ids(reviewPage)).containsExactly(review.id());
        assertThat(reviewPage.getTotalElements()).isEqualTo(1);
        assertThat(realPage.getTotalElements()).isEqualTo(2);
        assertThat(List.of(ids(realPage).getFirst(), ids(realSecond).getFirst()))
                .containsExactlyInAnyOrder(real.id(), real2.id());
        assertThat(ids(reviewAgain)).containsExactly(review.id());
        assertThat(entries(totals(surface)).values()).containsExactlyInAnyOrder(1L, 2L);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @DisplayName("many periods push out neither browse and text pages nor their totals")
    void should_keepBrowseAndTextPagesAndTotals_when_manyPeriodsAreSearched(Surface surface) {
        seed(surface, "Lystok", D);
        boolean masters = surface == Surface.MASTERS;
        PageRequest pageable = PageRequest.of(0, 20);
        Object browse = masters ? searchService.searchMasters(masterRequest(null, 0, 20, null), pageable)
                : searchService.searchSalons(salonRequest(null, 0, 20, null), pageable);
        Object text = masters ? searchService.searchMasters(masterRequest("Lystok", 0, 20, null), pageable)
                : searchService.searchSalons(salonRequest("Lystok", 0, 20, null), pageable);
        List<String> undatedCaches = masters
                ? List.of(SearchCacheNames.MASTERS_BROWSE, SearchCacheNames.MASTERS_QUERY, SearchCacheNames.MASTERS_TOTAL)
                : List.of(SearchCacheNames.SALONS_BROWSE, SearchCacheNames.SALONS_QUERY, SearchCacheNames.SALONS_TOTAL);
        List<Map<Object, Object>> before = undatedCaches.stream().map(this::entries).toList();
        assertThat(before).allSatisfy(cache -> assertThat(cache).isNotEmpty());

        UUID account = UUID.randomUUID();
        for (int from = 0; from < 16; from++) {
            for (int to = from; to < from + 10; to++) {
                dated(surface, new SearchPeriod(D.plusDays(from), D.plusDays(to)), 0, 20, null, account);
            }
        }

        assertThat(undatedCaches.stream().map(this::entries).toList()).isEqualTo(before);
        Object browseAgain = masters ? searchService.searchMasters(masterRequest(null, 0, 20, null), pageable)
                : searchService.searchSalons(salonRequest(null, 0, 20, null), pageable);
        Object textAgain = masters ? searchService.searchMasters(masterRequest("Lystok", 0, 20, null), pageable)
                : searchService.searchSalons(salonRequest("Lystok", 0, 20, null), pageable);
        assertThat(browseAgain).isSameAs(browse);
        assertThat(textAgain).isSameAs(text);
        nativeCache(pages(surface)).cleanUp();
        assertThat(nativeCache(pages(surface)).estimatedSize()).as("160 periods, bounded").isEqualTo(150);
    }

    @Test
    @DisplayName("both dated page caches hold at most 150 entries, the dated totals 500")
    void should_boundDatedCaches_when_readFromTheLiveCaches() {
        assertThat(datedCaches().stream()
                .map(name -> nativeCache(name).policy().eviction().orElseThrow().getMaximum())
                .toList())
                .containsExactly(150L, 150L, 500L, 500L);
    }

    // ── undated never meets dated ───────────────────────────────────────────────────────────

    private ResponseEntity<String> get(String url, UUID account) {
        HttpHeaders headers = new HttpHeaders();
        headers.add(ClientIpHeaders.CLIENT_IP, "10.7." + (int) (Math.random() * 250) + ".9");
        if (account != null) {
            headers.setBearerAuth(jwtTokenProvider.generateAccessToken(
                    account, "client-" + account + "@beautica.test", Role.CLIENT, clock.instant()));
        }
        return http.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private List<String> listedIds(ResponseEntity<String> response, Surface surface) {
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        String field = surface == Surface.MASTERS ? "masterId" : "salonId";
        List<String> ids = new ArrayList<>();
        objectMapper.readTree(response.getBody()).path("data").path("data")
                .forEach(row -> ids.add(row.path(field).asString()));
        return ids;
    }

    private static String url(Surface surface) {
        return "/api/v1/search/" + surface.name().toLowerCase(java.util.Locale.ROOT) + "?size=10";
    }

    private static String datedUrl(Surface surface) {
        return url(surface) + "&dateFrom=" + D + "&dateTo=" + D;
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @DisplayName("an undated search after a dated one lists everybody, and the reverse order hides the busy one")
    void should_returnEverybody_when_undatedSearchFollowsDatedOne(Surface surface) {
        String inPeriod = seed(surface, "Alpha", D).id().toString();
        String later = seed(surface, "Bravo", D.plusDays(10)).id().toString();
        UUID account = client();

        List<String> datedFirst = listedIds(get(datedUrl(surface), account), surface);
        List<String> undatedSecond = listedIds(get(url(surface), null), surface);
        clearCaches();
        List<String> undatedFirst = listedIds(get(url(surface), null), surface);
        List<String> datedSecond = listedIds(get(datedUrl(surface), account), surface);

        assertThat(datedFirst).as("dated first").containsExactly(inPeriod);
        assertThat(undatedSecond).containsExactlyInAnyOrder(inPeriod, later);
        assertThat(undatedFirst).containsExactlyInAnyOrder(inPeriod, later);
        assertThat(datedSecond).containsExactly(inPeriod);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @DisplayName("search without dates touches no dated cache and does not wait at the gate")
    void should_notTouchDatedCachesOrGate_when_noDates(Surface surface) {
        seed(surface, "Alpha", D);
        UUID account = client();
        permits.add(gate.tryEnter(account).orElseThrow());
        permits.add(gate.tryEnter(UUID.randomUUID()).orElseThrow());

        CompletableFuture<List<String>> anonymous = CompletableFuture.supplyAsync(
                () -> listedIds(get(url(surface), null), surface), pool);
        CompletableFuture<List<String>> signedIn = CompletableFuture.supplyAsync(
                () -> listedIds(get(url(surface) + "&page=0&sort=PRICE_ASC", account), surface), pool);

        assertThat(anonymous).succeedsWithin(Duration.ofSeconds(3));
        assertThat(signedIn).succeedsWithin(Duration.ofSeconds(3));
        assertThat(datedCaches()).allSatisfy(name -> assertThat(entries(name)).isEmpty());
        assertThat((int) ReflectionTestUtils.invokeMethod(gate, "waitingCount")).isZero();
        assertThat((int) ReflectionTestUtils.invokeMethod(gate, "accountCount")).as("only the two holders").isEqualTo(2);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @DisplayName("the undated methods reject a request with dates: cold, warm undated cache, page 5")
    void should_rejectDates_when_undatedMethodIsCalled(Surface surface) {
        seed(surface, "Alpha", D);
        boolean masters = surface == Surface.MASTERS;
        Runnable datedPageZero = undatedCall(masters, 0, D.toString());
        Runnable datedPageFive = undatedCall(masters, 5, D.toString());

        assertThatThrownBy(datedPageZero::run).as("cold cache").isInstanceOf(IllegalStateException.class);

        undatedCall(masters, 0, null).run();
        assertThat(entries(masters ? SearchCacheNames.MASTERS_BROWSE : SearchCacheNames.SALONS_BROWSE)).hasSize(1);

        assertThatThrownBy(datedPageZero::run).as("warm undated cache").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(datedPageFive::run).as("page 5").isInstanceOf(IllegalStateException.class);
    }

    private Runnable undatedCall(boolean masters, int page, String date) {
        PageRequest pageable = PageRequest.of(page, 20);
        if (masters) {
            MasterSearchRequest request = new MasterSearchRequest(
                    null, null, null, null, null, null, null, page, 20, null, date, date);
            return () -> searchService.searchMasters(request, pageable);
        }
        SalonSearchRequest request = new SalonSearchRequest(
                null, null, null, null, null, null, null, page, 20, null, date, date);
        return () -> searchService.searchSalons(request, pageable);
    }

    // ── incomplete pages (two computations of one key: two accounts, two slots) ─────────────

    /** The real caches, ticker, gate and probe; only the computation is scripted. */
    private DatedSearchService scripted(SearchService load) {
        return new DatedSearchService(load, caches, gate, probe, viewerSide, mock(DatedSearchRefusals.class));
    }

    private static final PageRequest FIRST = PageRequest.of(0, 20);

    private Page<?> search(DatedSearchService service, Surface surface, UUID account) {
        return surface == Surface.MASTERS
                ? service.searchMasters(masterRequest(null, 0, 20, null), DAY, FIRST, account)
                : service.searchSalons(salonRequest(null, 0, 20, null), DAY, FIRST, account);
    }

    /**
     * The slow computation starts first; the fast one of the same key finishes and stores before it. Returns the
     * service so that a third caller reads what is left in the cache.
     */
    @SuppressWarnings("unchecked")
    private DatedSearchService race(Surface surface, Page<Object> slow, Page<Object> fast) throws Exception {
        SearchService load = mock(SearchService.class);
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch slowMayFinish = new CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.stubbing.Answer<Object> answer = invocation -> {
            if (calls.incrementAndGet() > 1) {
                return fast;
            }
            slowStarted.countDown();
            assertThat(slowMayFinish.await(10, TimeUnit.SECONDS)).isTrue();
            return slow;
        };
        when(load.loadMastersInPeriod(any(), any(), any())).thenAnswer(answer);
        when(load.loadSalonsInPeriod(any(), any(), any())).thenAnswer(answer);
        DatedSearchService service = scripted(load);
        Future<Page<?>> first = pool.submit(() -> search(service, surface, UUID.randomUUID()));
        assertThat(slowStarted.await(10, TimeUnit.SECONDS)).isTrue();

        assertThat(search(service, surface, UUID.randomUUID())).isSameAs(fast);
        slowMayFinish.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS)).isSameAs(slow);
        return service;
    }

    private static Page<Object> complete() {
        return new PageImpl<>(List.of(), FIRST, 0);
    }

    private static Page<Object> incomplete() {
        return new IncompletePage<>(List.of(), FIRST, 0);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @DisplayName("a slower incomplete page does not replace a complete one")
    void should_keepCompletePage_when_incompleteOneFinishesLater(Surface surface) throws Exception {
        Page<Object> whole = complete();

        DatedSearchService service = race(surface, incomplete(), whole);

        assertThat(search(service, surface, UUID.randomUUID())).isSameAs(whole);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @DisplayName("an incomplete page lives just under one second and is gone at one second")
    void should_expireIncompletePageAfterOneSecond(Surface surface) {
        SearchService load = mock(SearchService.class);
        Page<Object> partial = incomplete();
        Page<Object> whole = complete();
        when(load.loadMastersInPeriod(any(), any(), any())).thenReturn((Page) partial, (Page) whole);
        when(load.loadSalonsInPeriod(any(), any(), any())).thenReturn((Page) partial, (Page) whole);
        DatedSearchService service = scripted(load);
        search(service, surface, UUID.randomUUID());

        ticker.advance(Duration.ofSeconds(1).minus(ONE_MILLI));
        Page<?> justBefore = search(service, surface, UUID.randomUUID());
        ticker.advance(ONE_MILLI);
        Page<?> after = search(service, surface, UUID.randomUUID());

        assertThat(justBefore).isSameAs(partial);
        assertThat(after).isSameAs(whole);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @DisplayName("a complete page that replaces an incomplete one lives 30 s")
    void should_live30Seconds_when_completePageReplacesIncompleteOne(Surface surface) throws Exception {
        Page<Object> whole = complete();
        race(surface, whole, incomplete());

        ticker.advance(Duration.ofSeconds(30).minus(ONE_MILLI));
        Map<Object, Object> justBefore = entries(pages(surface));
        ticker.advance(ONE_MILLI);

        assertThat(justBefore.values()).containsExactly(whole);
        assertThat(entries(pages(surface))).isEmpty();
    }

    // ── pages that are not cached ───────────────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(Surface.class)
    @DisplayName("page 5 is not cached and waits at the gate")
    void should_notCacheAndTakeGate_when_pageFive(Surface surface) throws Exception {
        seed(surface, "Alpha", D);
        UUID account = UUID.randomUUID();
        DatedSearchGate.Permit held = gate.tryEnter(account).orElseThrow();
        permits.add(held);

        Future<Page<?>> pageFive = pool.submit(() -> dated(surface, DAY, 5, 1, null, account));
        await().atMost(Duration.ofSeconds(3))
                .until(() -> (int) ReflectionTestUtils.invokeMethod(gate, "waitingCount") == 1);
        assertThat(pageFive).isNotDone();
        held.close();

        assertThat(pageFive.get(10, TimeUnit.SECONDS).getTotalElements()).isEqualTo(1);
        assertThat(entries(pages(surface))).isEmpty();
    }

    // ── eviction ────────────────────────────────────────────────────────────────────────────

    private void warm(Surface surface, Seeded seeded) {
        assertThat(ids(dated(surface, DAY, 0, 20))).containsExactly(seeded.id());
        assertThat(entries(pages(surface))).hasSize(1);
        assertThat(entries(totals(surface))).hasSize(1);
    }

    private void assertCleared(Surface surface) {
        assertThat(entries(pages(surface))).as("dated pages").isEmpty();
        assertThat(entries(totals(surface))).as("dated totals").isEmpty();
        assertThat(dated(surface, DAY, 0, 20).getContent()).isEmpty();
    }

    @Test
    @DisplayName("deactivating a salon clears the dated salon pages")
    void should_clearDatedPages_when_salonDeactivated() {
        Seeded salon = seed(Surface.SALONS, "Alpha", D);
        warm(Surface.SALONS, salon);

        salonService.deactivateSalon(jdbcTemplate.queryForObject(
                "SELECT owner_id FROM salons WHERE id = ?", UUID.class, salon.id()), salon.id());

        assertThat(entries(pages(Surface.SALONS))).as("dated pages").isEmpty();
        assertThat(entries(totals(Surface.SALONS))).as("dated totals").isEmpty();
        assertThat(dated(Surface.SALONS, DAY, 0, 20).getContent()).isEmpty();
    }

    @Test
    @DisplayName("deactivating a master clears the dated pages, dated totals and undated browse page (D17)")
    void should_clearSearchCaches_when_masterDeactivated() {
        Seeded master = seed(Surface.MASTERS, "Alpha", D);
        UUID userId = jdbcTemplate.queryForObject(
                "SELECT user_id FROM masters WHERE id = ?", UUID.class, master.masterId());
        warm(Surface.MASTERS, master);
        searchService.searchMasters(masterRequest(null, 0, 20, null), FIRST);
        assertThat(entries(SearchCacheNames.MASTERS_BROWSE)).hasSize(1);

        masterService.deactivateMaster(userId, master.masterId());

        assertThat(entries(pages(Surface.MASTERS))).as("dated pages").isEmpty();
        assertThat(entries(totals(Surface.MASTERS))).as("dated totals").isEmpty();
        assertThat(entries(SearchCacheNames.MASTERS_BROWSE)).as("undated browse page").isEmpty();
    }

    @Test
    @DisplayName("losing bookability (last service deleted) clears the dated master pages and totals")
    void should_clearDatedCaches_when_bookabilityLost() {
        Seeded master = seed(Surface.MASTERS, "Alpha", D);
        UUID userId = jdbcTemplate.queryForObject(
                "SELECT user_id FROM masters WHERE id = ?", UUID.class, master.masterId());
        UUID definitionId = jdbcTemplate.queryForObject(
                "SELECT service_def_id FROM master_services WHERE master_id = ?", UUID.class, master.masterId());
        warm(Surface.MASTERS, master);

        var token = new UsernamePasswordAuthenticationToken("by-date-it", null,
                List.of(new SimpleGrantedAuthority("ROLE_" + Role.INDEPENDENT_MASTER.name())));
        token.setDetails(userId);
        SecurityContextHolder.getContext().setAuthentication(token);
        serviceCatalogService.deactivateServiceDefinition(userId, definitionId);
        SecurityContextHolder.clearContext();

        assertCleared(Surface.MASTERS);
    }
}
