package com.beautica.search.service;

import com.beautica.auth.filter.RateLimitName;
import com.beautica.auth.filter.RateLimitRefusals;
import com.beautica.common.exception.SearchRateLimitedException;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Per-account limit of dated searches (phase 757 D5, SRCH-48): one token per request, whatever the period. The
 * per-address limit of search (SRCH-25) stays in {@code AuthRateLimitFilter} and is charged as before.
 */
@Component
@RequiredArgsConstructor
public class DatedSearchLimiter {

    private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);

    /** Bound by name to {@code RateLimitConfig#datedSearchBuckets}. */
    private final LoadingCache<String, Bucket> datedSearchBuckets;
    private final RateLimitRefusals rateLimitRefusals;

    /** @throws SearchRateLimitedException 429 when the account has used up its budget */
    public void consume(UUID accountId) {
        ConsumptionProbe probe = datedSearchBuckets.get(accountId.toString()).tryConsumeAndReturnRemaining(1);
        if (!probe.isConsumed()) {
            rateLimitRefusals.record(RateLimitName.DATED_SEARCH, accountId.toString());
            long retryAfterSeconds = (probe.getNanosToWaitForRefill() + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND;
            throw new SearchRateLimitedException(Math.max(1L, retryAfterSeconds));
        }
    }
}
