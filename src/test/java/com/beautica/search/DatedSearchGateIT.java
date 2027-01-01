package com.beautica.search;

import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.common.repository.ConnectionPoolProbe;
import com.beautica.master.service.ScheduleDateMath;
import com.beautica.search.service.DatedSearchGate;
import com.beautica.search.service.DatedSearchRefusals;
import com.beautica.search.service.SearchCacheNames;
import com.beautica.search.service.SearchService;
import com.beautica.support.BookableMasterSeeder;
import com.beautica.support.ClientIpHeaders;
import com.beautica.support.HeldDbLock;
import com.zaxxer.hikari.HikariDataSource;
import io.github.bucket4j.Bucket;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Phase 757 D6 — the gate over real HTTP and a real database. "The gate is full" means: the test itself holds
 * both application slots with two accounts of its own.
 */
@TestPropertySource(properties = "spring.datasource.hikari.connection-timeout=1000")
@DisplayName("Search by day or period — the gate (phase 757 D6)")
class DatedSearchGateIT extends AbstractFreeInPeriodIT {

    private static final LocalDate D = LocalDate.of(2027, 3, 8);
    /** The gate's own limit is 4 s; one computation at a time behind a lock would need many times that. */
    private static final Duration WAIT_PLUS_MARGIN = Duration.ofSeconds(8);
    private static final Duration ANSWER_BOUND = Duration.ofSeconds(20);
    private static final String MASTERS = "masters";
    private static final String SALONS = "salons";

    @LocalServerPort
    private int port;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private DatedSearchGate gate;

    @Autowired
    private DataSource dataSource;

    @Autowired
    @Qualifier("datedSearchBuckets")
    private LoadingCache<String, Bucket> datedSearchBuckets;

    @MockitoSpyBean
    private ConnectionPoolProbe connectionPoolProbe;

    @MockitoSpyBean
    private DatedSearchRefusals refusals;

    @MockitoSpyBean
    private ScheduleDateMath scheduleDateMath;

    @MockitoSpyBean
    private SearchService searchService;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<DatedSearchGate.Permit> permits = new ArrayList<>();
    private final List<Connection> borrowed = new ArrayList<>();
    private final List<CompletableFuture<?>> inFlight = new ArrayList<>();

    @AfterEach
    void releaseEverything() throws Exception {
        returnConnections();
        permits.forEach(DatedSearchGate.Permit::close);
        for (CompletableFuture<?> request : inFlight) {
            request.handle((ok, error) -> null).get(ANSWER_BOUND.toSeconds(), TimeUnit.SECONDS);
        }
        assertThat(freeAppSlots()).as("no slot leaks between tests").isEqualTo(2);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────

    private void seedOneFreeProvider() {
        UUID masterId = BookableMasterSeeder.insertIndependentMaster(jdbcTemplate, "Gatekeeper");
        BookableMasterSeeder.assignNewIndependentService(jdbcTemplate, masterId);
        for (int i = 0; i < 5; i++) {
            BookableMasterSeeder.seedCustomHoursOverride(
                    jdbcTemplate, masterId, D.plusDays(i), LocalTime.of(9, 0), LocalTime.of(12, 0));
        }
    }

    private String token(UUID account) {
        return jwtTokenProvider.generateAccessToken(
                account, "client-" + account + "@beautica.test", Role.CLIENT, clock.instant());
    }

    private HttpRequest request(String path, String token) {
        int a = ThreadLocalRandom.current().nextInt(1, 250);
        int b = ThreadLocalRandom.current().nextInt(1, 250);
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + token)
                .header(ClientIpHeaders.CLIENT_IP, "10.20." + a + "." + b)
                .timeout(ANSWER_BOUND)
                .GET().build();
    }

    private CompletableFuture<HttpResponse<String>> send(String path, String token) {
        CompletableFuture<HttpResponse<String>> future =
                http.sendAsync(request(path, token), HttpResponse.BodyHandlers.ofString());
        inFlight.add(future);
        return future;
    }

    private static String dated(String surface, LocalDate day) {
        return "/api/v1/search/" + surface + "?dateFrom=" + day + "&dateTo=" + day;
    }

    private HttpResponse<String> answer(CompletableFuture<HttpResponse<String>> future) throws Exception {
        return future.get(ANSWER_BOUND.toSeconds(), TimeUnit.SECONDS);
    }

    private DatedSearchGate.Permit holdSlot() {
        DatedSearchGate.Permit permit = gate.tryEnter(UUID.randomUUID()).orElseThrow();
        permits.add(permit);
        return permit;
    }

    private void fillGate() {
        holdSlot();
        holdSlot();
    }

    private int waiting() {
        return ReflectionTestUtils.invokeMethod(gate, "waitingCount");
    }

    private int accounts() {
        return ReflectionTestUtils.invokeMethod(gate, "accountCount");
    }

    private int freeAppSlots() {
        return ReflectionTestUtils.invokeMethod(gate, "freeAppSlots");
    }

    private void awaitWaiting(int expected) {
        await().atMost(Duration.ofSeconds(3)).until(() -> waiting() == expected);
    }

    private HikariDataSource hikari() throws SQLException {
        return dataSource.unwrap(HikariDataSource.class);
    }

    private int activeConnections() throws SQLException {
        return hikari().getHikariPoolMXBean().getActiveConnections();
    }

    private void borrowWholePool() throws SQLException {
        int max = hikari().getMaximumPoolSize();
        while (borrowed.size() < max) {
            try {
                borrowed.add(dataSource.getConnection());
            } catch (SQLException stillInUse) {
                throw new IllegalStateException("could not borrow the whole pool", stillInUse);
            }
        }
    }

    private void returnConnections() throws SQLException {
        for (Connection connection : borrowed) {
            connection.close();
        }
        borrowed.clear();
    }

    /** Signed in and its token validity cached, so the next request needs no database before the search. */
    private String warmToken(UUID account) throws Exception {
        String token = token(account);
        assertThat(answer(send(dated(SALONS, D.plusDays(4)), token)).statusCode()).isEqualTo(200);
        clearSearchCaches();
        return token;
    }

    private void clearSearchCaches() {
        List.of(SearchCacheNames.MASTERS_DATED, SearchCacheNames.SALONS_DATED,
                        SearchCacheNames.MASTERS_DATED_TOTAL, SearchCacheNames.SALONS_DATED_TOTAL)
                .forEach(name -> caches.getCache(name).clear());
    }

    private void assert503AndEverythingFree(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
        assertThat(response.headers().firstValue("Retry-After")).contains("2");
        assertThat(freeAppSlots()).isEqualTo(2);
        assertThat(accounts()).as("account map is empty").isZero();
        assertThat(waiting()).isZero();
    }

    // ── a full gate ─────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("20 callers of one key at a full gate are all answered within the wait, not one after another")
    void should_answerAll_when_20CallersShareOneKeyAndGateIsFull() throws Exception {
        seedOneFreeProvider();
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tokens.add(token(client()));
        }
        fillGate();

        long start = System.nanoTime();
        List<CompletableFuture<HttpResponse<String>>> answers =
                tokens.stream().map(token -> send(dated(MASTERS, D), token)).toList();
        for (CompletableFuture<HttpResponse<String>> future : answers) {
            HttpResponse<String> response = answer(future);
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.headers().firstValue("Retry-After")).contains("2");
        }

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(WAIT_PLUS_MARGIN);
        assertThat(accounts()).as("only the two holders are left").isEqualTo(2);
        assertThat(waiting()).isZero();
    }

    @Test
    @DisplayName("waiting requests do not hold up an eviction")
    void should_notDelayEviction_when_requestsWait() throws Exception {
        seedOneFreeProvider();
        answer(send(dated(MASTERS, D), token(client())));
        assertThat(((org.springframework.cache.caffeine.CaffeineCache)
                caches.getCache(SearchCacheNames.MASTERS_DATED)).getNativeCache().asMap()).hasSize(1);
        fillGate();
        send(dated(MASTERS, D.plusDays(1)), token(client()));
        send(dated(MASTERS, D.plusDays(1)), token(client()));
        awaitWaiting(2);

        CompletableFuture<Void> eviction = CompletableFuture.runAsync(
                () -> caches.getCache(SearchCacheNames.MASTERS_DATED).clear());

        assertThat(eviction).succeedsWithin(Duration.ofSeconds(1));
        assertThat(waiting()).as("they were still waiting").isEqualTo(2);
    }

    @Test
    @DisplayName("waiting requests hold no database connection")
    void should_holdNoConnection_when_waiting() throws Exception {
        seedOneFreeProvider();
        List<String> tokens = List.of(token(client()), token(client()), token(client()), token(client()));
        fillGate();

        tokens.forEach(token -> send(dated(MASTERS, D), token));
        awaitWaiting(4);

        await().atMost(Duration.ofSeconds(2)).until(() -> activeConnections() == 0);
        assertThat(waiting()).as("they were still waiting").isEqualTo(4);
    }

    @Test
    @DisplayName("a cached page is served while the gate is full")
    void should_serveCachedPage_when_gateIsFull() throws Exception {
        seedOneFreeProvider();
        HttpResponse<String> first = answer(send(dated(MASTERS, D), token(client())));
        fillGate();

        CompletableFuture<HttpResponse<String>> cached = send(dated(MASTERS, D), token(client()));

        assertThat(cached).succeedsWithin(Duration.ofSeconds(2));
        assertThat(cached.get().statusCode()).isEqualTo(200);
        assertThat(cached.get().body()).contains("Gatekeeper");
        assertThat(first.body()).contains("Gatekeeper");
    }

    @Test
    @DisplayName("one client's masters and salons search both complete, also behind two other accounts")
    void should_completeBothRequests_when_oneClientSearches() throws Exception {
        seedOneFreeProvider();
        UUID account = client();
        String token = token(account);
        DatedSearchGate.Permit first = holdSlot();
        DatedSearchGate.Permit second = holdSlot();

        CompletableFuture<HttpResponse<String>> masters = send(dated(MASTERS, D), token);
        CompletableFuture<HttpResponse<String>> salons = send(dated(SALONS, D), token);
        awaitWaiting(2);
        first.close();
        second.close();

        assertThat(answer(masters).statusCode()).isEqualTo(200);
        assertThat(answer(salons).statusCode()).isEqualTo(200);
        assertThat(accounts()).isZero();

        clearSearchCaches();
        CompletableFuture<HttpResponse<String>> mastersAlone = send(dated(MASTERS, D), token);
        CompletableFuture<HttpResponse<String>> salonsAlone = send(dated(SALONS, D), token);
        assertThat(answer(mastersAlone).statusCode()).isEqualTo(200);
        assertThat(answer(salonsAlone).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("the request that waited reads the cache again and computes nothing")
    void should_computeOnce_when_sameKeyWaited() throws Exception {
        seedOneFreeProvider();
        String one = token(client());
        String two = token(client());
        DatedSearchGate.Permit first = holdSlot();
        holdSlot();

        CompletableFuture<HttpResponse<String>> a = send(dated(MASTERS, D), one);
        CompletableFuture<HttpResponse<String>> b = send(dated(MASTERS, D), two);
        awaitWaiting(2);
        // One slot only: the two waiting requests run strictly one after the other.
        first.close();

        assertThat(answer(a).body()).contains("Gatekeeper");
        assertThat(answer(b).body()).contains("Gatekeeper");
        verify(searchService, times(1)).loadMastersInPeriod(any(), any(), any());
    }

    // ── what becomes a 503 ──────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("statement timeout: 503 with Retry-After, both slots free, account map empty")
    void should_answer503AndFreeSlot_when_statementTimesOut() throws Exception {
        seedOneFreeProvider();
        String token = warmToken(client());

        HttpResponse<String> response;
        try (HeldDbLock lock = HeldDbLock.masterServicesTable(dataSource)) {
            response = answer(send(dated(MASTERS, D), token));
        }

        assert503AndEverythingFree(response);
        verify(refusals).record(DatedSearchRefusals.Reason.TIMEOUT);
    }

    @Test
    @DisplayName("transaction timeout: 503 with Retry-After, both slots free, account map empty")
    void should_answer503AndFreeSlot_when_transactionTimesOut() throws Exception {
        seedOneFreeProvider();
        String token = warmToken(client());
        AtomicBoolean once = new AtomicBoolean();
        CountDownLatch neverOpened = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (once.compareAndSet(false, true)) {
                // Lets the read transaction's 5 s deadline pass before its next statement.
                neverOpened.await(5_300, TimeUnit.MILLISECONDS);
            }
            return invocation.callRealMethod();
        }).when(scheduleDateMath).today();

        HttpResponse<String> response = answer(send(dated(MASTERS, D), token));

        assert503AndEverythingFree(response);
        verify(refusals).record(DatedSearchRefusals.Reason.TIMEOUT);
    }

    @Test
    @DisplayName("probe passes, then the pool is full: 503 with Retry-After, slots free, account map empty")
    void should_answer503AndFreeSlot_when_noConnection() throws Exception {
        seedOneFreeProvider();
        String token = warmToken(client());
        doAnswer(invocation -> {
            borrowWholePool();
            return true;
        }).when(connectionPoolProbe).canAcquireWithoutWaiting();

        HttpResponse<String> response = answer(send(dated(MASTERS, D), token));
        returnConnections();

        assert503AndEverythingFree(response);
        verify(refusals).record(DatedSearchRefusals.Reason.NO_CONNECTION);
    }

    @Test
    @DisplayName("exhausted pool: the probe refuses at once, 503 with Retry-After, nothing computed")
    void should_answer503AndFreeSlot_when_poolIsExhausted() throws Exception {
        seedOneFreeProvider();
        String token = warmToken(client());
        borrowWholePool();

        HttpResponse<String> response = answer(send(dated(MASTERS, D), token));
        returnConnections();

        assert503AndEverythingFree(response);
        verify(refusals).record(DatedSearchRefusals.Reason.NO_CONNECTION);
        verify(searchService, times(0)).loadMastersInPeriod(any(), any(), any());
    }

    // ── what the account limit does not charge ──────────────────────────────────────────────

    @Test
    @DisplayName("suggestions and undated search cost nothing in the dated limiter; a dated search costs one")
    void should_chargeNothing_when_suggestionsOrUndatedSearch() throws Exception {
        UUID account = client();
        String token = token(account);

        HttpResponse<String> suggestions = answer(send(
                "/api/v1/search/suggestions?q=%D0%BC%D0%B0%D0%BD&dateFrom=" + D + "&dateTo=" + D, token));
        HttpResponse<String> undated = answer(send("/api/v1/search/masters", token));

        assertThat(suggestions.statusCode()).isEqualTo(200);
        assertThat(undated.statusCode()).isEqualTo(200);
        assertThat(datedSearchBuckets.getIfPresent(account.toString())).isNull();

        answer(send(dated(MASTERS, D), token));
        assertThat(datedSearchBuckets.get(account.toString()).getAvailableTokens()).isEqualTo(59);
    }
}
