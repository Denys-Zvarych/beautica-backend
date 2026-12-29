package com.beautica.common.cache;

import com.github.benmanes.caffeine.cache.Expiry;

import java.time.Duration;

/**
 * Write-based Caffeine expiry for page caches: an {@link IncompletePage} lives {@link #INCOMPLETE_TTL}, every
 * other value the cache's normal {@code ttl}. An update takes its time from the NEW value, never the rest of
 * the old one; a read changes nothing. A short lifetime rather than "never stored", so that callers waiting on
 * one {@code sync = true} key share the first answer instead of each computing again.
 */
public final class IncompletePageExpiry implements Expiry<Object, Object> {

    static final Duration INCOMPLETE_TTL = Duration.ofSeconds(1);

    private final long ttlNanos;

    public IncompletePageExpiry(Duration ttl) {
        if (ttl.compareTo(INCOMPLETE_TTL) < 0) {
            throw new IllegalArgumentException("ttl must be at least " + INCOMPLETE_TTL);
        }
        this.ttlNanos = ttl.toNanos();
    }

    @Override
    public long expireAfterCreate(Object key, Object value, long currentTime) {
        return lifetime(value);
    }

    @Override
    public long expireAfterUpdate(Object key, Object value, long currentTime, long currentDuration) {
        return lifetime(value);
    }

    @Override
    public long expireAfterRead(Object key, Object value, long currentTime, long currentDuration) {
        return currentDuration;
    }

    private long lifetime(Object value) {
        return value instanceof IncompletePage<?> ? INCOMPLETE_TTL.toNanos() : ttlNanos;
    }
}
