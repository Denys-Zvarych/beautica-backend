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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
 * <p>Concurrency (B687 D6): one {@link CompletableFuture} per in-flight fetch; {@link ReentrantLock}, never
 * {@code synchronized}, guards only the decision, so nothing blocks on it during the network call. On TTL expiry one
 * caller fetches; every other keeps verifying against the stale set. A caller with a cold cache or an unknown
 * {@code kid} waits for the running fetch and re-checks. The refetch floor counts from the moment a fetch ENDS.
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
     * @param emptyRefetchInterval the floor while NOTHING is cached (B687 B-P3)
     */
    public record Options(Duration fixedTtl, Duration defaultTtl, Duration minTtl, Duration maxTtl,
                          Duration minRefetchInterval, Duration maxStale, Duration lockWait,
                          Duration emptyRefetchInterval) {

        static final Duration DEFAULT_LOCK_WAIT = Duration.ofSeconds(10);

        /** App Check shape (B514): fixed TTL, no Cache-Control, stale forever. */
        public static Options fixedTtl(Duration ttl, Duration minRefetchInterval) {
            return new Options(ttl, ttl, ttl, ttl, minRefetchInterval, null, DEFAULT_LOCK_WAIT,
                    minRefetchInterval);
        }

        /**
         * Google / Apple shape (D10): max-age clamped to [10 min, 24 h], refetch once per 60 s (5 s while nothing is
         * cached), stale up to 7 days.
         */
        public static Options cacheControl() {
            return new Options(null, Duration.ofHours(1), Duration.ofMinutes(10), Duration.ofHours(24),
                    Duration.ofSeconds(60), Duration.ofDays(7), DEFAULT_LOCK_WAIT, Duration.ofSeconds(5));
        }

        public Options withLockWait(Duration wait) {
            return new Options(fixedTtl, defaultTtl, minTtl, maxTtl, minRefetchInterval, maxStale, wait,
                    emptyRefetchInterval);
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

    /** The running fetch (null result = it failed); guarded by {@link #refreshLock}. */
    private CompletableFuture<Snapshot> inFlight;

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
            current = refresh(now, null, true);
        } else if (current.expiresAt().isBefore(now)) {
            current = refresh(now, current, false);
        }
        if (kid == null) {
            return Optional.empty();
        }
        PublicKey key = current.keys().get(kid);
        if (key == null) {
            key = refresh(now, current, true).keys().get(kid);
        }
        return Optional.ofNullable(key);
    }

    /** Test seam: forgets the cached key set (the next call is a cold one). Not used by production code. */
    public void clearForTest() {
        snapshot = null;
    }

    /** An empty cache retries sooner: until a fetch succeeds, every caller is refused. */
    private boolean refetchAllowed(Instant now) {
        Instant last = lastFetchAttempt;
        Duration floor = snapshot == null ? options.emptyRefetchInterval() : options.minRefetchInterval();
        return last == null || !last.plus(floor).isAfter(now);
    }

    /**
     * Single flight: at most one fetch runs, and the lock is held only to decide who runs it — never during it.
     *
     * @param seen the set the caller holds (null when cold)
     * @param wait whether to wait for an in-flight fetch (cold cache, unknown {@code kid}) or keep serving
     *             {@code seen} (TTL expiry)
     */
    private Snapshot refresh(Instant now, Snapshot seen, boolean wait) {
        CompletableFuture<Snapshot> running;
        CompletableFuture<Snapshot> mine = null;
        refreshLock.lock();
        try {
            running = inFlight;
            if (running == null) {
                Snapshot latest = snapshot;
                if (latest != null && latest != seen) {
                    return latest; // another thread refreshed since the caller read
                }
                if (!refetchAllowed(now)) {
                    return staleOrUnavailable(seen, now);
                }
                mine = new CompletableFuture<>();
                inFlight = mine;
            }
        } finally {
            refreshLock.unlock();
        }
        if (mine != null) {
            return fetch(mine, now, seen);
        }
        return wait ? await(running, now, seen) : seen;
    }

    private Snapshot fetch(CompletableFuture<Snapshot> mine, Instant now, Snapshot seen) {
        Snapshot fresh = null;
        RuntimeException failure = null;
        try {
            Fetched fetched = source.fetch();
            fresh = new Snapshot(fetched.keys(), now, now.plus(options.ttlFor(fetched)));
        } catch (RuntimeException e) {
            failure = e;
        } finally {
            settle(mine, fresh);
        }
        if (failure != null) {
            failureSink.accept(failure);
            return staleOrUnavailable(seen, now);
        }
        return fresh;
    }

    /** Ends the flight whatever happened (an {@code Error} included), so no waiter is left behind. */
    private void settle(CompletableFuture<Snapshot> mine, Snapshot fresh) {
        refreshLock.lock();
        try {
            if (fresh != null) {
                snapshot = fresh;
            }
            lastFetchAttempt = clock.instant();
            inFlight = null;
        } finally {
            refreshLock.unlock();
        }
        mine.complete(fresh);
    }

    /** Bounded wait: a stuck fetch can never park every caller (and its virtual-thread carrier) forever. */
    private Snapshot await(CompletableFuture<Snapshot> running, Instant now, Snapshot seen) {
        try {
            Snapshot fresh = running.get(options.lockWait().toMillis(), TimeUnit.MILLISECONDS);
            return fresh != null ? fresh : staleOrUnavailable(seen, now);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return staleOrUnavailable(seen, now);
        } catch (ExecutionException | TimeoutException e) {
            return staleOrUnavailable(seen, now);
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
