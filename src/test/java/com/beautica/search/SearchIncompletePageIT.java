package com.beautica.search;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.service.BookingMasterService;
import com.beautica.common.cache.IncompletePage;
import com.beautica.search.dto.LocationFilter;
import com.beautica.search.dto.MasterSearchRequest;
import com.beautica.search.dto.MasterSearchResult;
import com.beautica.search.dto.SalonSearchRequest;
import com.beautica.search.dto.SalonSearchResult;
import com.beautica.search.service.SearchCacheNames;
import com.beautica.search.service.SearchService;
import com.beautica.search.service.StrictBookableResolver;
import com.beautica.support.BookableMasterSeeder;
import com.beautica.support.LocalityTestLookup;
import com.github.benmanes.caffeine.cache.Ticker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;

/**
 * Phase 765 (SRCH-E08): a search page built while another computation of a master's strict verdict is stuck is
 * served, never memoized as a total, and forgotten after 1 s. "Another search" is a direct
 * {@link StrictBookableResolver#resolve} whose computation is held on a latch; page time is a fake {@link Ticker}.
 */
@Import(SearchIncompletePageIT.PageTickerConfig.class)
@DisplayName("Search — an incomplete page is kept for 1 s only")
class SearchIncompletePageIT extends AbstractIntegrationTest {

    private static final String CITY = "Вінниця";
    private static final Duration SHORT_JOIN = Duration.ofMillis(100);
    private static final Duration ALMOST_ONE_SECOND = Duration.ofMillis(999);
    private static final Duration ONE_MILLI = Duration.ofMillis(1);
    private static final int PAGE_SIZE = 20;

    @TestConfiguration(proxyBeanMethods = false)
    static class PageTickerConfig {
        @Bean
        FakeTicker searchPageTestTicker() {
            return new FakeTicker();
        }
    }

    static final class FakeTicker implements Ticker {
        private final AtomicLong nanos = new AtomicLong();

        @Override
        public long read() {
            return nanos.get();
        }

        void advance(Duration duration) {
            nanos.addAndGet(duration.toNanos());
        }
    }

    /** The three code paths that build a page from a strict set. */
    enum Path { MASTERS, SALONS_STATIC, SALONS_SERVICE_FILTER }

    /** Two providers, each bookable through one master; {@code heldMasterId} belongs to the second. */
    private record Seeded(UUID firstId, UUID secondId, UUID firstMasterId, UUID heldMasterId) {
        List<UUID> both() {
            return List.of(firstId, secondId);
        }
    }

    @Autowired
    private SearchService searchService;

    @Autowired
    private StrictBookableResolver resolver;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private FakeTicker ticker;

    @MockitoSpyBean
    private BookingMasterService bookingMasterService;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final CountDownLatch release = new CountDownLatch(1);
    private Future<?> owner;
    private Object originalJoinTimeout;

    @AfterEach
    void releaseHeldComputation() throws Exception {
        release.countDown();
        try {
            if (owner != null) {
                owner.get(10, TimeUnit.SECONDS);
            }
        } finally {
            if (originalJoinTimeout != null) {
                ReflectionTestUtils.setField(resolver, "joinTimeout", originalJoinTimeout);
            }
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    // ── incomplete page ──────────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(Path.class)
    @DisplayName("should answer with what is known when another computation is stuck")
    void should_returnPartialPage_when_incomplete(Path path) throws Exception {
        Seeded seeded = seed(path);
        shortenJoin();
        hold(seeded.heldMasterId());

        Page<?> page = search(path, seeded, 0);

        assertThat(page).isInstanceOf(IncompletePage.class);
        assertThat(ids(page)).containsExactly(seeded.firstId());
        assertThat(page.getTotalElements()).isEqualTo(1L);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    @DisplayName("should store no total when an incomplete page has rows")
    void should_notStoreTotal_when_incomplete(Path path) throws Exception {
        Seeded seeded = seed(path);
        shortenJoin();
        hold(seeded.heldMasterId());

        Page<?> page = search(path, seeded, 0);

        assertThat(page).isInstanceOf(IncompletePage.class);
        assertThat(entries(totalCache(path))).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    @DisplayName("should answer an empty page and store no total 0 when every candidate is stuck")
    void should_notStoreTotal_when_incompleteAndEmpty(Path path) throws Exception {
        Seeded seeded = seed(path);
        shortenJoin();
        hold(seeded.firstMasterId(), seeded.heldMasterId());

        Page<?> page = search(path, seeded, 0);

        assertThat(page).isInstanceOf(IncompletePage.class);
        assertThat(page.getContent()).isEmpty();
        assertThat(page.getTotalElements()).isZero();
        assertThat(entries(totalCache(path))).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    @DisplayName("should store no recovered total when the incomplete page is past the last row")
    void should_notStoreTotal_when_incompleteAndOutOfRange(Path path) throws Exception {
        Seeded seeded = seed(path);
        shortenJoin();
        hold(seeded.heldMasterId());

        Page<?> page = search(path, seeded, 1);

        assertThat(page).isInstanceOf(IncompletePage.class);
        assertThat(page.getContent()).isEmpty();
        assertThat(page.getTotalElements()).isEqualTo(1L);
        assertThat(entries(totalCache(path))).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    @DisplayName("should store neither page nor total when an incomplete page is number 5")
    void should_storeNothing_when_incompletePageIsNeverCached(Path path) throws Exception {
        Seeded seeded = seed(path);
        shortenJoin();
        hold(seeded.heldMasterId());

        Page<?> page = search(path, seeded, 5);

        assertThat(page).isInstanceOf(IncompletePage.class);
        assertThat(entries(pageCache(path))).isEmpty();
        assertThat(entries(totalCache(path))).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    @DisplayName("should keep an incomplete page just under one second and drop it at one second")
    void should_forgetPageAfterOneSecond_when_incomplete(Path path) throws Exception {
        Seeded seeded = seed(path);
        shortenJoin();
        hold(seeded.heldMasterId());
        Page<?> partial = search(path, seeded, 0);
        finishHeldComputation();

        ticker.advance(ALMOST_ONE_SECOND);
        Page<?> justBefore = search(path, seeded, 0);
        ticker.advance(ONE_MILLI);

        assertThat(justBefore).isSameAs(partial);
        assertThat(entries(pageCache(path))).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    @DisplayName("should list everybody when searched again one second after an incomplete page")
    void should_returnEverybody_when_searchedAfterOneSecond(Path path) throws Exception {
        Seeded seeded = seed(path);
        shortenJoin();
        hold(seeded.heldMasterId());
        search(path, seeded, 0);
        finishHeldComputation();

        ticker.advance(Duration.ofSeconds(1));
        Page<?> page = search(path, seeded, 0);

        assertThat(page).isNotInstanceOf(IncompletePage.class);
        assertThat(ids(page)).containsExactlyInAnyOrderElementsOf(seeded.both());
        assertThat(page.getTotalElements()).isEqualTo(2L);
        assertThat(entries(totalCache(path))).containsExactly(2L);
    }

    // ── complete page: today's lifetime, one case per page cache ─────────────

    @Test
    @DisplayName("should keep a complete masters browse page for 60 s")
    void should_keepNormalLifetime_when_completeMastersBrowsePage() {
        seed(Path.MASTERS);

        assertLifetime(SearchCacheNames.MASTERS_BROWSE, Duration.ofSeconds(60),
                () -> searchService.searchMasters(masterRequest(null), PageRequest.of(0, PAGE_SIZE)));
    }

    @Test
    @DisplayName("should keep a complete masters free-text page for 30 s")
    void should_keepNormalLifetime_when_completeMastersQueryPage() {
        seed(Path.MASTERS);

        assertLifetime(SearchCacheNames.MASTERS_QUERY, Duration.ofSeconds(30),
                () -> searchService.searchMasters(masterRequest("Lystok"), PageRequest.of(0, PAGE_SIZE)));
    }

    @Test
    @DisplayName("should keep a complete salons browse page for 60 s")
    void should_keepNormalLifetime_when_completeSalonsBrowsePage() {
        seed(Path.SALONS_STATIC);

        assertLifetime(SearchCacheNames.SALONS_BROWSE, Duration.ofSeconds(60),
                () -> searchService.searchSalons(salonRequest(null, null), PageRequest.of(0, PAGE_SIZE)));
    }

    @Test
    @DisplayName("should keep a complete salons free-text page for 30 s")
    void should_keepNormalLifetime_when_completeSalonsQueryPage() {
        seed(Path.SALONS_STATIC);

        assertLifetime(SearchCacheNames.SALONS_QUERY, Duration.ofSeconds(30),
                () -> searchService.searchSalons(salonRequest("Lystok", null), PageRequest.of(0, PAGE_SIZE)));
    }

    // ── one key, many callers ────────────────────────────────────────────────

    @Test
    @DisplayName("should compute the page once and answer 20 callers within 2 s when it is incomplete")
    void should_computeOnce_when_manyCallersShareAnIncompleteKey() throws Exception {
        int callers = 20;
        Seeded seeded = seed(Path.MASTERS);
        hold(seeded.heldMasterId());
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Page<?>>> answers = new ArrayList<>(callers);
        for (int i = 0; i < callers; i++) {
            answers.add(pool.submit(() -> {
                ready.countDown();
                assertThat(go.await(10, TimeUnit.SECONDS)).isTrue();
                return search(Path.MASTERS, seeded, 0);
            }));
        }
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();

        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        go.countDown();
        List<Page<?>> pages = new ArrayList<>(callers);
        for (Future<Page<?>> answer : answers) {
            pages.add(answer.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
        }

        assertThat(pages.get(0)).isInstanceOf(IncompletePage.class);
        assertThat(ids(pages.get(0))).containsExactly(seeded.firstId());
        assertThat(pages).as("one computation, shared by every caller")
                .allSatisfy(page -> assertThat(page).isSameAs(pages.get(0)));
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    private Seeded seed(Path path) {
        if (path == Path.MASTERS) {
            UUID first = BookableMasterSeeder.insertIndependentMaster(jdbcTemplate, "Lystok");
            BookableMasterSeeder.makeIndependentBookable(jdbcTemplate, first);
            UUID second = BookableMasterSeeder.insertIndependentMaster(jdbcTemplate, "Kalyna");
            BookableMasterSeeder.makeIndependentBookable(jdbcTemplate, second);
            return new Seeded(first, second, first, second);
        }
        UUID firstSalon = BookableMasterSeeder.insertSalon(jdbcTemplate, "Lystok");
        UUID firstMaster = BookableMasterSeeder.addBookableSalonMaster(jdbcTemplate, firstSalon);
        UUID secondSalon = BookableMasterSeeder.insertSalon(jdbcTemplate, "Kalyna");
        UUID secondMaster = BookableMasterSeeder.addBookableSalonMaster(jdbcTemplate, secondSalon);
        return new Seeded(firstSalon, secondSalon, firstMaster, secondMaster);
    }

    private void shortenJoin() {
        originalJoinTimeout = ReflectionTestUtils.getField(resolver, "joinTimeout");
        ReflectionTestUtils.setField(resolver, "joinTimeout", SHORT_JOIN);
    }

    /** Starts "another search" that claims the given masters and stays inside their computation. */
    private void hold(UUID... masterIds) throws InterruptedException {
        List<UUID> held = List.of(masterIds);
        CountDownLatch computing = new CountDownLatch(1);
        BookingMasterService spy = AopTestUtils.getUltimateTargetObject(bookingMasterService);
        doAnswer(invocation -> {
            Collection<UUID> requested = invocation.getArgument(0);
            if (computing.getCount() > 0 && requested.containsAll(held)) {
                computing.countDown();
                assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            }
            return invocation.callRealMethod();
        }).when(spy).computeBookableAssignmentIds(org.mockito.ArgumentMatchers.any());
        owner = pool.submit(() -> resolver.resolve(held, "held-by-test"));
        assertThat(computing.await(10, TimeUnit.SECONDS)).as("the other computation started").isTrue();
    }

    private void finishHeldComputation() throws Exception {
        release.countDown();
        owner.get(10, TimeUnit.SECONDS);
    }

    private Page<?> search(Path path, Seeded seeded, int pageNumber) {
        PageRequest pageable = PageRequest.of(pageNumber, PAGE_SIZE);
        return switch (path) {
            case MASTERS -> searchService.searchMasters(masterRequest(null), pageable);
            case SALONS_STATIC -> searchService.searchSalons(salonRequest(null, null), pageable);
            case SALONS_SERVICE_FILTER ->
                    searchService.searchSalons(salonRequest(null, List.of(serviceSlug(seeded.firstId()))), pageable);
        };
    }

    private void assertLifetime(String cacheName, Duration ttl, java.util.function.Supplier<Page<?>> search) {
        Page<?> first = search.get();
        assertThat(first).isNotInstanceOf(IncompletePage.class);
        assertThat(first.getContent()).isNotEmpty();
        assertThat(entries(cacheName)).as("the page went into %s", cacheName).hasSize(1);

        ticker.advance(ttl.minus(ONE_MILLI));
        Page<?> justBefore = search.get();
        ticker.advance(ONE_MILLI);

        assertThat(justBefore).isSameAs(first);
        assertThat(entries(cacheName)).isEmpty();
    }

    private UUID cityId() {
        return LocalityTestLookup.majorCityIdByName(jdbcTemplate, CITY);
    }

    private MasterSearchRequest masterRequest(String q) {
        return new MasterSearchRequest(new LocationFilter(cityId(), null), q, null,
                null, null, null, null, null, null, null, null, null);
    }

    private SalonSearchRequest salonRequest(String q, List<String> serviceTypeSlugs) {
        return new SalonSearchRequest(new LocationFilter(cityId(), null), q, null,
                null, null, null, null, null, null, serviceTypeSlugs, null, null);
    }

    /** Slug of the salon's seeded service type; both salons are seeded with the same one. */
    private String serviceSlug(UUID salonId) {
        return jdbcTemplate.queryForObject(
                "SELECT st.slug FROM service_types st JOIN service_definitions sd ON sd.service_type_id = st.id "
                        + "WHERE sd.owner_id = ?", String.class, salonId);
    }

    private static List<UUID> ids(Page<?> page) {
        return page.getContent().stream()
                .map(row -> row instanceof MasterSearchResult master
                        ? master.masterId()
                        : ((SalonSearchResult) row).salonId())
                .toList();
    }

    private static String totalCache(Path path) {
        return path == Path.MASTERS ? SearchCacheNames.MASTERS_TOTAL : SearchCacheNames.SALONS_TOTAL;
    }

    private static String pageCache(Path path) {
        return path == Path.MASTERS ? SearchCacheNames.MASTERS_BROWSE : SearchCacheNames.SALONS_BROWSE;
    }

    /** Live (unexpired) values of one cache. */
    private Collection<Object> entries(String cacheName) {
        var nativeCache = ((CaffeineCache) cacheManager.getCache(cacheName)).getNativeCache();
        nativeCache.cleanUp();
        Map<Object, Object> live = Map.copyOf(nativeCache.asMap());
        return live.values();
    }
}
