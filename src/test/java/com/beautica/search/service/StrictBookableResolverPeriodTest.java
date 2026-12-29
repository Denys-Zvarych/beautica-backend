package com.beautica.search.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.booking.service.BookingMasterService;
import com.beautica.common.DateRange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("StrictBookableResolver — period verdicts (phase 766)")
class StrictBookableResolverPeriodTest {

    private static final UUID MASTER = UUID.randomUUID();
    private static final UUID ASSIGNMENT_FIRST = UUID.randomUUID();
    private static final UUID ASSIGNMENT_SECOND = UUID.randomUUID();
    private static final DateRange FIRST = new DateRange(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 7));
    private static final DateRange SECOND = new DateRange(LocalDate.of(2027, 3, 8), LocalDate.of(2027, 3, 14));

    @Mock
    private BookingMasterService bookingMasterService;

    private final ExecutorService pool = Executors.newFixedThreadPool(8);
    private ConcurrentMapCacheManager cacheManager;

    @BeforeEach
    void setUp() {
        cacheManager = new ConcurrentMapCacheManager(
                BookingMasterService.BOOKABLE_ASSIGNMENTS_CACHE,
                BookingMasterService.BOOKABLE_ASSIGNMENTS_WINDOW_CACHE);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    @DisplayName("parallel cold resolves of one period compute the master once")
    void should_computeOnce_when_samePeriodInParallel() throws Exception {
        int threads = 8;
        // The owner holds its compute until every thread has looked the master up.
        CountDownLatch allMissed = new CountDownLatch(threads);
        cacheManager = countingCacheManager(allMissed);
        StrictBookableResolver resolver = resolver(Duration.ofSeconds(5));
        when(bookingMasterService.computeBookableAssignmentIds(any(), any())).thenAnswer(invocation -> {
            assertThat(allMissed.await(5, TimeUnit.SECONDS)).isTrue();
            return Map.of(MASTER, Set.of(ASSIGNMENT_FIRST));
        });
        List<Future<StrictBookableResolver.StrictBookableSet>> results = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> resolver.resolve(List.of(MASTER), "test", FIRST)));
        }

        for (Future<StrictBookableResolver.StrictBookableSet> result : results) {
            assertThat(result.get(10, TimeUnit.SECONDS).assignmentIds()).containsExactly(ASSIGNMENT_FIRST);
        }
        verify(bookingMasterService, times(1)).computeBookableAssignmentIds(List.of(MASTER), FIRST);
    }

    @Test
    @DisplayName("two periods in flight never share a computation or a cache entry")
    void should_computeSeparately_when_periodsDiffer() throws Exception {
        StrictBookableResolver resolver = resolver(Duration.ofSeconds(1));
        CountDownLatch firstComputing = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        when(bookingMasterService.computeBookableAssignmentIds(any(), any())).thenAnswer(invocation -> {
            if (FIRST.equals(invocation.getArgument(1))) {
                firstComputing.countDown();
                assertThat(releaseFirst.await(10, TimeUnit.SECONDS)).isTrue();
                return Map.of(MASTER, Set.of(ASSIGNMENT_FIRST));
            }
            return Map.of(MASTER, Set.of(ASSIGNMENT_SECOND));
        });

        try {
            Future<StrictBookableResolver.StrictBookableSet> first =
                    pool.submit(() -> resolver.resolve(List.of(MASTER), "first", FIRST));
            assertThat(firstComputing.await(5, TimeUnit.SECONDS)).isTrue();
            StrictBookableResolver.StrictBookableSet second = pool
                    .submit(() -> resolver.resolve(List.of(MASTER), "second", SECOND))
                    .get(5, TimeUnit.SECONDS);
            releaseFirst.countDown();

            assertThat(second.assignmentIds()).containsExactly(ASSIGNMENT_SECOND);
            assertThat(second.incomplete()).isFalse();
            assertThat(first.get(5, TimeUnit.SECONDS).assignmentIds()).containsExactly(ASSIGNMENT_FIRST);
            assertThat(windowEntry(FIRST)).isEqualTo(Set.of(ASSIGNMENT_FIRST));
            assertThat(windowEntry(SECOND)).isEqualTo(Set.of(ASSIGNMENT_SECOND));
        } finally {
            releaseFirst.countDown();
        }
    }

    @Test
    @DisplayName("a failed owner: the joiner leaves the master out of this one answer and caches nothing")
    void should_leaveOutOnceAndNotCache_when_ownerFails() throws Exception {
        StrictBookableResolver resolver = resolver(Duration.ofSeconds(5));
        CountDownLatch ownerComputing = new CountDownLatch(1);
        CountDownLatch failOwner = new CountDownLatch(1);
        when(bookingMasterService.computeBookableAssignmentIds(any(), any()))
                .thenAnswer(invocation -> {
                    ownerComputing.countDown();
                    assertThat(failOwner.await(10, TimeUnit.SECONDS)).isTrue();
                    throw new QueryTimeoutException("statement cancelled");
                })
                .thenReturn(Map.of(MASTER, Set.of(ASSIGNMENT_FIRST)));

        try {
            Future<StrictBookableResolver.StrictBookableSet> owner =
                    pool.submit(() -> resolver.resolve(List.of(MASTER), "owner", FIRST));
            assertThat(ownerComputing.await(5, TimeUnit.SECONDS)).isTrue();
            Thread[] joinerThread = new Thread[1];
            Future<StrictBookableResolver.StrictBookableSet> joiner = pool.submit(() -> {
                joinerThread[0] = Thread.currentThread();
                return resolver.resolve(List.of(MASTER), "joiner", FIRST);
            });
            awaitParked(joinerThread);
            failOwner.countDown();

            StrictBookableResolver.StrictBookableSet left = joiner.get(5, TimeUnit.SECONDS);
            assertThatThrownBy(() -> owner.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(QueryTimeoutException.class);

            assertThat(left.isEmpty()).isTrue();
            assertThat(left.incomplete()).isTrue();
            assertThat(windowEntry(FIRST)).isNull();
            assertThat(resolver.resolve(List.of(MASTER), "next", FIRST).masterIds())
                    .as("left out once only: the next resolve computes again")
                    .containsExactly(MASTER);
        } finally {
            failOwner.countDown();
        }
    }

    @Test
    @DisplayName("a stalled owner: the joiner leaves the master out without computing or caching")
    void should_leaveOutOnceAndNotCache_when_joinTimesOut() throws Exception {
        StrictBookableResolver resolver = resolver(Duration.ofMillis(200));
        CountDownLatch ownerComputing = new CountDownLatch(1);
        CountDownLatch releaseOwner = new CountDownLatch(1);
        when(bookingMasterService.computeBookableAssignmentIds(any(), any())).thenAnswer(invocation -> {
            ownerComputing.countDown();
            assertThat(releaseOwner.await(10, TimeUnit.SECONDS)).isTrue();
            return Map.of(MASTER, Set.of(ASSIGNMENT_FIRST));
        });

        try {
            Future<StrictBookableResolver.StrictBookableSet> owner =
                    pool.submit(() -> resolver.resolve(List.of(MASTER), "owner", FIRST));
            assertThat(ownerComputing.await(5, TimeUnit.SECONDS)).isTrue();

            StrictBookableResolver.StrictBookableSet joiner = pool
                    .submit(() -> resolver.resolve(List.of(MASTER), "joiner", FIRST))
                    .get(5, TimeUnit.SECONDS);

            assertThat(joiner.isEmpty()).isTrue();
            assertThat(joiner.incomplete()).isTrue();
            assertThat(windowEntry(FIRST)).isNull();
            verify(bookingMasterService, times(1)).computeBookableAssignmentIds(any(), any());
            releaseOwner.countDown();
            assertThat(owner.get(5, TimeUnit.SECONDS).masterIds()).containsExactly(MASTER);
        } finally {
            releaseOwner.countDown();
        }
    }

    @Test
    @DisplayName("without a period the period cache is never obtained, read or written")
    void should_notTouchPeriodCache_when_noPeriod() {
        ConcurrentMapCacheManager spied = org.mockito.Mockito.spy(cacheManager);
        cacheManager = spied;
        StrictBookableResolver resolver = resolver(Duration.ofSeconds(1));
        when(bookingMasterService.computeBookableAssignmentIds(any()))
                .thenReturn(Map.of(MASTER, Set.of(ASSIGNMENT_FIRST)));

        resolver.resolve(List.of(MASTER), "test", null);

        verify(spied, never()).getCache(BookingMasterService.BOOKABLE_ASSIGNMENTS_WINDOW_CACHE);
        verify(bookingMasterService, never()).computeBookableAssignmentIds(any(), any());
        assertThat(spied.getCache(BookingMasterService.BOOKABLE_ASSIGNMENTS_CACHE)
                .get(BookingMasterService.bookableAssignmentsCacheKey(MASTER)).get())
                .isEqualTo(Set.of(ASSIGNMENT_FIRST));
    }

    @Test
    @DisplayName("a period resolves only the first DATED_CANDIDATE_CAP candidates and warns once, without ids")
    void should_resolveOnlyTheFirstDatedCapCandidates_when_periodAndCapExceeded() {
        int cap = StrictBookableResolver.DATED_CANDIDATE_CAP;
        List<UUID> candidates = randomIds(cap + 1);
        stubEveryPeriodCandidateBookable();
        ArgumentCaptor<Collection<UUID>> computed = idsCaptor();

        LogCapture logs = LogCapture.start();
        StrictBookableResolver.StrictBookableSet result;
        try {
            result = resolver(Duration.ofSeconds(1)).resolve(candidates, "test", FIRST);
        } finally {
            logs.stop();
        }

        verify(bookingMasterService).computeBookableAssignmentIds(computed.capture(), any());
        assertThat(computed.getValue()).containsExactlyElementsOf(candidates.subList(0, cap));
        assertThat(result.masterIds()).hasSize(cap).doesNotContain(candidates.get(cap));
        assertThat(result.assignmentIds()).hasSize(cap);
        assertThat(result.incomplete()).isFalse();
        assertThat(logs.warnings()).containsExactly(
                "Strict bookability candidate cap hit on test: 1001+ candidates, resolving the first 1000");
    }

    @Test
    @DisplayName("exactly DATED_CANDIDATE_CAP candidates with a period: all computed, no WARN")
    void should_notWarn_when_periodAndCandidatesEqualDatedCap() {
        List<UUID> candidates = randomIds(StrictBookableResolver.DATED_CANDIDATE_CAP);
        stubEveryPeriodCandidateBookable();

        LogCapture logs = LogCapture.start();
        StrictBookableResolver.StrictBookableSet result;
        try {
            result = resolver(Duration.ofSeconds(1)).resolve(candidates, "test", FIRST);
        } finally {
            logs.stop();
        }

        assertThat(result.masterIds()).containsExactlyInAnyOrderElementsOf(candidates);
        assertThat(logs.warnings()).isEmpty();
    }

    @Test
    @DisplayName("without a period the dated cap does not apply")
    void should_computeAll_when_noPeriodAndCandidatesExceedDatedCap() {
        List<UUID> candidates = randomIds(StrictBookableResolver.DATED_CANDIDATE_CAP + 1);
        when(bookingMasterService.computeBookableAssignmentIds(any())).thenReturn(Map.of());
        ArgumentCaptor<Collection<UUID>> computed = idsCaptor();

        resolver(Duration.ofSeconds(1)).resolve(candidates, "test", null);

        verify(bookingMasterService).computeBookableAssignmentIds(computed.capture());
        assertThat(computed.getValue()).containsExactlyElementsOf(candidates);
    }

    private static List<UUID> randomIds(int count) {
        return java.util.stream.Stream.generate(UUID::randomUUID).limit(count).toList();
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Collection<UUID>> idsCaptor() {
        return ArgumentCaptor.forClass(Collection.class);
    }

    private void stubEveryPeriodCandidateBookable() {
        when(bookingMasterService.computeBookableAssignmentIds(any(), any())).thenAnswer(invocation -> {
            Collection<UUID> ids = invocation.getArgument(0);
            return ids.stream().collect(Collectors.toMap(id -> id, id -> Set.of(UUID.randomUUID())));
        });
    }

    /** The resolver's WARN messages, formatted, between {@code start} and {@code stop}. */
    private record LogCapture(Logger logger, ListAppender<ILoggingEvent> appender) {

        static LogCapture start() {
            Logger logger = (Logger) LoggerFactory.getLogger(StrictBookableResolver.class);
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            logger.addAppender(appender);
            return new LogCapture(logger, appender);
        }

        void stop() {
            logger.detachAppender(appender);
        }

        List<String> warnings() {
            return appender.list.stream()
                    .filter(e -> e.getLevel() == Level.WARN)
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
        }
    }

    private StrictBookableResolver resolver(Duration joinTimeout) {
        return new StrictBookableResolver(
                cacheManager, bookingMasterService, mock(PlatformTransactionManager.class), joinTimeout);
    }

    private Object windowEntry(DateRange period) {
        Cache.ValueWrapper wrapper = cacheManager.getCache(BookingMasterService.BOOKABLE_ASSIGNMENTS_WINDOW_CACHE)
                .get(BookingMasterService.bookableAssignmentsWindowCacheKey(MASTER, period));
        return wrapper == null ? null : wrapper.get();
    }

    /** Blocks until the joiner is parked in its bounded wait on the owner's future. */
    private static void awaitParked(Thread[] thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread joiner = thread[0];
            if (joiner != null && joiner.getState() == Thread.State.TIMED_WAITING
                    && java.util.Arrays.stream(joiner.getStackTrace())
                            .anyMatch(f -> f.getMethodName().equals("awaitJoined"))) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("the joiner never reached its wait");
    }

    private static ConcurrentMapCacheManager countingCacheManager(CountDownLatch lookups) {
        return new ConcurrentMapCacheManager(
                BookingMasterService.BOOKABLE_ASSIGNMENTS_CACHE,
                BookingMasterService.BOOKABLE_ASSIGNMENTS_WINDOW_CACHE) {
            @Override
            protected Cache createConcurrentMapCache(String name) {
                return new ConcurrentMapCache(name, new ConcurrentHashMap<>(), true) {
                    @Override
                    public ValueWrapper get(Object key) {
                        lookups.countDown();
                        return super.get(key);
                    }
                };
            }
        };
    }
}
