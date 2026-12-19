package com.beautica.common.security.jwks;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * B671 (D1, D10) — one JWKS URI's signing keys ({@code kid → RSA public key}): fetched through a {@link KeySource},
 * cached per {@link Options}. Extracted from {@code AppCheckJwks} (B514), whose behaviour is unchanged: it passes
 * {@link Options#fixedTtl} and ignores {@code Cache-Control}. One instance per URI; instances share nothing.
 *
 * <p>Rules: one fetch at a time (single-flight); an unknown {@code kid} triggers at most one refetch per
 * {@code minRefetchInterval}, whatever triggered it, so a forged {@code kid} or an outage never turns into a fetch per
 * request; a failed fetch keeps serving the last good set (stale-on-error) for {@code maxStale} past its expiry
 * (unlimited when null); a failed fetch with nothing usable cached is {@link JwksUnavailableException}.
 *
 * <p>Concurrency: {@link ReentrantLock}, never {@code synchronized}, so a fetch never pins a virtual-thread carrier.
 * On TTL expiry only the {@code tryLock} winner fetches; every other caller keeps verifying against the stale set.
 * Callers block only when nothing is cached yet, or on an unknown {@code kid} (the refetch may bring it).
 */
public final class JwksKeyCache {

    private static final Logger log = LoggerFactory.getLogger(JwksKeyCache.class);

    /** Result of one fetch: the parsed keys and, when the response carried one, its {@code Cache-Control: max-age}. */
    public record Fetched(Map<String, PublicKey> keys, Optional<Duration> maxAge) {
        public Fetched {
            keys = Map.copyOf(keys);
        }

        public static Fetched withoutMaxAge(Map<String, PublicKey> keys) {
            return new Fetched(keys, Optional.empty());
        }
    }

    /** Fetches and parses one key set; throws on any failure. */
    @FunctionalInterface
    public interface KeySource {
        Fetched fetch();
    }

    /**
     * @param fixedTtl           when set, every key set lives exactly this long and {@code Cache-Control} is ignored
     * @param defaultTtl         lifetime when {@code fixedTtl} is null and the response had no {@code max-age}
     * @param minTtl             floor of the honoured {@code max-age}
     * @param maxTtl             ceiling of the honoured {@code max-age}
     * @param minRefetchInterval floor between two fetches, whatever triggered them
     * @param maxStale           how long past expiry the last good set is still served after failures; null = forever
     * @param lockWait           how long a blocked caller waits for the in-flight fetch before giving up; must exceed
     *                           the fetch's own deadline ({@link JwksHttpSource}: connect + read timeout)
     */
    public record Options(Duration fixedTtl, Duration defaultTtl, Duration minTtl, Duration maxTtl,
                          Duration minRefetchInterval, Duration maxStale, Duration lockWait) {

        static final Duration DEFAULT_LOCK_WAIT = Duration.ofSeconds(10);

        /** App Check shape (B514): fixed TTL, no Cache-Control, stale forever. */
        public static Options fixedTtl(Duration ttl, Duration minRefetchInterval) {
            return new Options(ttl, ttl, ttl, ttl, minRefetchInterval, null, DEFAULT_LOCK_WAIT);
        }

        /** Google / Apple shape (D10): max-age clamped to [10 min, 24 h], refetch once per 60 s, stale up to 7 days. */
        public static Options cacheControl() {
            return new Options(null, Duration.ofHours(1), Duration.ofMinutes(10), Duration.ofHours(24),
                    Duration.ofSeconds(60), Duration.ofDays(7), DEFAULT_LOCK_WAIT);
        }

        public Options withLockWait(Duration wait) {
            return new Options(fixedTtl, defaultTtl, minTtl, maxTtl, minRefetchInterval, maxStale, wait);
        }

        Duration ttlFor(Fetched fetched) {
            if (fixedTtl != null) {
                return fixedTtl;
            }
            Duration wanted = fetched.maxAge().orElse(defaultTtl);
            if (wanted.compareTo(minTtl) < 0) {
                return minTtl;
            }
            return wanted.compareTo(maxTtl) > 0 ? maxTtl : wanted;
        }
    }

    private record Snapshot(Map<String, PublicKey> keys, Instant fetchedAt, Instant expiresAt) {
    }

    private final String name;
    private final KeySource source;
    private final Options options;
    private final Clock clock;
    private final Consumer<RuntimeException> failureSink;
    private final ReentrantLock refreshLock = new ReentrantLock();

    private volatile Snapshot snapshot;
    private volatile Instant lastFetchAttempt;

    /** Failures are logged as {@code <name> jwks fetch failed: <ExceptionClass>} — never a body or message. */
    public JwksKeyCache(String name, KeySource source, Options options, Clock clock) {
        this(name, source, options, clock, null);
    }

    /** {@code failureSink} replaces the default WARN line (e.g. an {@code ExternalCallFailure} line). */
    public JwksKeyCache(String name, KeySource source, Options options, Clock clock,
                        Consumer<RuntimeException> failureSink) {
        this.name = Objects.requireNonNull(name, "name");
        this.source = Objects.requireNonNull(source, "source");
        this.options = Objects.requireNonNull(options, "options");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.failureSink = failureSink != null ? failureSink
                : e -> log.warn("{} jwks fetch failed: {}", this.name, e.getClass().getSimpleName());
    }

    /**
     * @return the key for {@code kid}, or empty when the provider does not publish it (→ invalid token)
     * @throws JwksUnavailableException when no usable key set could be fetched
     */
    public Optional<PublicKey> keyFor(String kid) {
        Instant now = clock.instant();
        Snapshot current = snapshot;
        if (current == null) {
            current = refreshBlocking(now, null);
        } else if (current.expiresAt().isBefore(now)) {
            current = refreshUnlessBusy(now, current);
        }
        if (kid == null) {
            return Optional.empty();
        }
        PublicKey key = current.keys().get(kid);
        if (key == null && refetchAllowed(now)) {
            current = refreshBlocking(now, current);
            key = current.keys().get(kid);
        }
        return Optional.ofNullable(key);
    }

    /** Test seam: forgets the cached key set (the next call is a cold one). Not used by production code. */
    public void clearForTest() {
        snapshot = null;
    }

    private boolean refetchAllowed(Instant now) {
        Instant last = lastFetchAttempt;
        return last == null || !last.plus(options.minRefetchInterval()).isAfter(now);
    }

    /** Expiry path: the lock winner refreshes; everyone else serves {@code stale} instead of queueing. */
    private Snapshot refreshUnlessBusy(Instant now, Snapshot stale) {
        if (!refreshLock.tryLock()) {
            return stale;
        }
        try {
            return refreshLocked(now, stale);
        } finally {
            refreshLock.unlock();
        }
    }

    /** Empty cache or unknown kid: wait (bounded) for the in-flight fetch — there is nothing better to serve. */
    private Snapshot refreshBlocking(Instant now, Snapshot stale) {
        if (!acquireWithinDeadline()) {
            return staleOrUnavailable(stale, now);
        }
        try {
            return refreshLocked(now, stale);
        } finally {
            refreshLock.unlock();
        }
    }

    /** Bounded wait: a stuck fetch can never park every caller (and its virtual-thread carrier) forever. */
    private boolean acquireWithinDeadline() {
        try {
            return refreshLock.tryLock(options.lockWait().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Caller holds the lock. */
    private Snapshot refreshLocked(Instant now, Snapshot stale) {
        Snapshot latest = snapshot;
        if (latest != null && latest != stale) {
            return latest; // another thread refreshed while this one waited
        }
        if (!refetchAllowed(now)) {
            return staleOrUnavailable(stale, now);
        }
        lastFetchAttempt = now;
        try {
            Fetched fetched = source.fetch();
            Snapshot fresh = new Snapshot(fetched.keys(), now, now.plus(options.ttlFor(fetched)));
            snapshot = fresh;
            return fresh;
        } catch (RuntimeException e) {
            failureSink.accept(e);
            return staleOrUnavailable(stale, now);
        }
    }

    private Snapshot staleOrUnavailable(Snapshot stale, Instant now) {
        if (stale != null && withinStaleWindow(stale, now)) {
            return stale;
        }
        throw new JwksUnavailableException("jwks unavailable");
    }

    private boolean withinStaleWindow(Snapshot stale, Instant now) {
        Duration maxStale = options.maxStale();
        return maxStale == null || !stale.expiresAt().plus(maxStale).isBefore(now);
    }
}
