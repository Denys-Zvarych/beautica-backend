package com.beautica.search.service;

import com.beautica.common.cache.IncompletePage;
import com.beautica.common.exception.SearchBusyException;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.repository.ConnectionPoolProbe;
import com.beautica.common.security.ReviewViewerSide;
import com.beautica.search.dto.LocationFilter;
import com.beautica.search.dto.MasterSearchRequest;
import com.beautica.search.dto.MasterSearchResult;
import com.beautica.search.dto.SalonSearchRequest;
import com.beautica.search.dto.SalonSearchResult;
import com.beautica.search.dto.SearchPeriod;
import com.beautica.search.dto.SearchSort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Search by day or period (phase 757 D7): reads its own page caches, and on a miss enters
 * {@link DatedSearchGate}, reads again, computes and stores.
 *
 * <p>Deliberately no {@code @Cacheable} and no transaction here: a caller that waits must hold neither a cache
 * lock nor a database connection. The computation runs in {@code SearchService#loadMastersInPeriod} /
 * {@code #loadSalonsInPeriod}; both slots are free again when a method here returns, before the controller's
 * favourites and photo queries.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DatedSearchService {

    /** As the undated caches: only pages 0 to 4 are kept. */
    private static final int CACHED_PAGES = 5;

    private static final int MAX_CAUSE_DEPTH = 20;

    private final SearchService searchService;
    private final CacheManager cacheManager;
    private final DatedSearchGate datedSearchGate;
    private final ConnectionPoolProbe connectionPoolProbe;
    private final ReviewViewerSide reviewViewerSide;
    private final DatedSearchRefusals datedSearchRefusals;

    public Page<MasterSearchResult> searchMasters(
            MasterSearchRequest request, SearchPeriod period, Pageable pageable, UUID accountId) {
        PageKey key = new PageKey(request.location(), NormalizedSearchQuery.cacheKey(request.q()),
                request.category(), request.sort(), request.minPrice(), request.maxPrice(), request.minRating(),
                request.normalizedServiceTypeSlugs(), pageable.getPageNumber(), pageable.getPageSize(),
                reviewViewerSide.reviewViewer(), period);
        return answer(SearchCacheNames.MASTERS_DATED, key, pageable, accountId,
                () -> searchService.loadMastersInPeriod(request, period, pageable));
    }

    public Page<SalonSearchResult> searchSalons(
            SalonSearchRequest request, SearchPeriod period, Pageable pageable, UUID accountId) {
        PageKey key = new PageKey(request.location(), NormalizedSearchQuery.cacheKey(request.q()),
                request.category(), request.sort(), request.minPrice(), request.maxPrice(), request.minRating(),
                request.normalizedServiceTypeSlugs(), pageable.getPageNumber(), pageable.getPageSize(),
                reviewViewerSide.reviewViewer(), period);
        return answer(SearchCacheNames.SALONS_DATED, key, pageable, accountId,
                () -> searchService.loadSalonsInPeriod(request, period, pageable));
    }

    private <T> Page<T> answer(
            String cacheName, PageKey key, Pageable pageable, UUID accountId, Supplier<Page<T>> load) {
        Cache cache = pageable.getPageNumber() < CACHED_PAGES ? requireCache(cacheName) : null;
        Page<T> cached = read(cache, key);
        if (cached != null) {
            return cached;
        }
        try (DatedSearchGate.Permit permit =
                     datedSearchGate.tryEnter(accountId).orElseThrow(SearchBusyException::new)) {
            // Somebody may have finished the same search while this request waited.
            Page<T> finished = read(cache, key);
            if (finished != null) {
                return finished;
            }
            Page<T> computed = compute(load);
            store(cache, key, computed);
            return computed;
        }
    }

    private <T> Page<T> compute(Supplier<Page<T>> load) {
        if (!connectionPoolProbe.canAcquireWithoutWaiting()) {
            datedSearchRefusals.record(DatedSearchRefusals.Reason.NO_CONNECTION);
            throw new SearchBusyException();
        }
        try {
            return load.get();
        } catch (RuntimeException ex) {
            Throwable busy = busyCause(ex);
            if (busy == null) {
                throw ex;
            }
            report(busy);
            throw new SearchBusyException();
        }
    }

    /**
     * The statement timeout, transaction timeout or missing connection behind {@code ex}, else {@code null}.
     * A Postgres cancel arrives in several shapes (see {@code GlobalExceptionHandler#handleQueryTimeout}), so the
     * cause chain is walked. Hibernate reports an expired transaction timeout before a statement as its own
     * {@code TransactionException}.
     */
    private static Throwable busyCause(Throwable ex) {
        Throwable current = ex;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (isStatementTimeout(current)
                    || current instanceof TransactionTimedOutException
                    || current instanceof CannotCreateTransactionException
                    || isHibernateTransactionTimeout(current)) {
                return current;
            }
            current = current.getCause();
        }
        return null;
    }

    private static boolean isStatementTimeout(Throwable t) {
        return t instanceof QueryTimeoutException
                || t instanceof org.hibernate.QueryTimeoutException
                || t instanceof jakarta.persistence.QueryTimeoutException;
    }

    private static boolean isHibernateTransactionTimeout(Throwable t) {
        return t instanceof org.hibernate.TransactionException
                && Objects.toString(t.getMessage(), "").contains("timeout expired");
    }

    /** A cancelled statement keeps the ERROR line it has everywhere else (B769); class names only (§I). */
    private void report(Throwable busy) {
        if (isStatementTimeout(busy)) {
            ExternalCallFailure.of("postgres", "query")
                    .reason("statement_timeout")
                    .detail(busy.getClass().getSimpleName() + " in dated search")
                    .log(log);
        }
        datedSearchRefusals.record(busy instanceof CannotCreateTransactionException
                ? DatedSearchRefusals.Reason.NO_CONNECTION
                : DatedSearchRefusals.Reason.TIMEOUT);
    }

    private Cache requireCache(String cacheName) {
        return Objects.requireNonNull(cacheManager.getCache(cacheName), cacheName);
    }

    @SuppressWarnings("unchecked")
    private static <T> Page<T> read(Cache cache, PageKey key) {
        if (cache == null) {
            return null;
        }
        Cache.ValueWrapper wrapper = cache.get(key);
        return wrapper == null ? null : (Page<T>) wrapper.get();
    }

    /** Without a lock a slower incomplete page must not replace a complete one. */
    private static void store(Cache cache, PageKey key, Page<?> page) {
        if (cache == null) {
            return;
        }
        if (page instanceof IncompletePage<?>) {
            cache.putIfAbsent(key, page);
        } else {
            cache.put(key, page);
        }
    }

    /** The undated page key plus both days. */
    private record PageKey(
            LocationFilter location, String q, String category, SearchSort sort,
            BigDecimal minPrice, BigDecimal maxPrice, BigDecimal minRating, List<String> serviceTypeSlugs,
            int page, int size, boolean reviewSide, SearchPeriod period) {
    }
}
