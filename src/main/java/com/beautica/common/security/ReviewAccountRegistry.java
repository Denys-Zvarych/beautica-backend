package com.beautica.common.security;

import com.beautica.common.TransientDbFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;

/**
 * B590 (SRCH-34/35, GST-90) — in-memory side sets of the review wall: flagged user ids, review-provider master ids and
 * review-salon ids (owner flagged), plus their booking slugs. The flag is set only by operator SQL (AUTH-90) and the sets
 * hold a handful of ids, so every discovery check on the request path (profile, slots, booking link, viewer side) is a
 * memory lookup: <b>zero extra statements for any real viewer</b>, and nothing lazy is ever read on a request, async or
 * job thread. The sets are reloaded at startup and every {@code app.review-account.refresh-ms} (default 30 s); an
 * operator flag change reaches the hiding within about 90 s (30 s refresh + the 60 s search cache TTL). The B589 booking wall stays DB-direct and is unaffected.
 *
 * <p><b>Never serves traffic empty by accident.</b> The first load runs synchronously in
 * {@link #afterSingletonsInstantiated()} — before the web server accepts a request — with bounded retry and backoff; if
 * it cannot succeed the context fails to start (readiness never goes UP) rather than serving every review provider to
 * real viewers. A later refresh that fails keeps the last good snapshot and logs at ERROR (plus a failure counter), except a DB connection failure within 5 minutes of the last successful load, which logs WARN.
 * In slices that never build the registry there is nothing to hide.
 */
@Component
public class ReviewAccountRegistry implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(ReviewAccountRegistry.class);

    /** The three side sets and the slugs (lower-cased) of the review providers. */
    public record Snapshot(Set<UUID> userIds, Set<UUID> masterIds, Set<UUID> salonIds,
                           Set<String> masterSlugs, Set<String> salonSlugs) {
        static final Snapshot EMPTY = new Snapshot(Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
    }

    static final int STARTUP_ATTEMPTS = 6;
    static final Duration TRANSIENT_WARN_WINDOW = Duration.ofMinutes(5);
    private static final long STARTUP_BACKOFF_START_MS = 250L;

    private final ReviewAccountSnapshotRepository repository;
    private final LongConsumer sleeper;
    private final Counter failures;
    private final AtomicLong generation = new AtomicLong();
    private volatile Snapshot snapshot = Snapshot.EMPTY;
    private volatile boolean loaded;
    private volatile Instant lastSuccess;
    private final Clock clock;

    @Autowired
    public ReviewAccountRegistry(ReviewAccountSnapshotRepository repository, MeterRegistry meterRegistry,
                                 Clock clock) {
        this(repository, meterRegistry, ReviewAccountRegistry::sleepMillis, clock);
    }

    /** Test seam: injectable sleeper (package-private). */
    ReviewAccountRegistry(ReviewAccountSnapshotRepository repository, MeterRegistry meterRegistry,
                          LongConsumer sleeper, Clock clock) {
        this.repository = repository;
        this.sleeper = sleeper;
        this.clock = clock;
        this.failures = Counter.builder("review_account_registry_refresh_failures_total")
                .description("Failed review-account registry loads").register(meterRegistry);
    }

    /** Synchronous first load, before the web server starts; retries with exponential backoff, then fails the boot. */
    @Override
    public void afterSingletonsInstantiated() {
        long backoff = STARTUP_BACKOFF_START_MS;
        for (int attempt = 1; attempt <= STARTUP_ATTEMPTS; attempt++) {
            if (refresh()) {
                return;
            }
            if (attempt < STARTUP_ATTEMPTS) {
                sleeper.accept(backoff);
                backoff *= 2;
            }
        }
        throw new IllegalStateException("Review-account registry could not be loaded; refusing to serve traffic");
    }

    /** {@code true} once a snapshot has been loaded (readiness signal). */
    public boolean isLoaded() {
        return loaded;
    }

    @Scheduled(fixedDelayString = "${app.review-account.refresh-ms:30000}",
            initialDelayString = "${app.review-account.refresh-ms:30000}")
    public boolean refresh() {
        // Latest-started load wins: an older in-flight load never overwrites a newer snapshot.
        long mine = generation.incrementAndGet();
        try {
            Snapshot fresh = repository.load();
            if (generation.get() == mine) {
                snapshot = fresh;
            }
            loaded = true;
            lastSuccess = clock.instant();
            return true;
        } catch (RuntimeException ex) {
            // Keep the previous snapshot. The throwable is attached at ERROR; PII safety relies on the fixed parameterless
            // SQL, logServerErrorDetail=false and SentryPiiScrubber replacing DB exception values.
            failures.increment();
            if (isShortOutage(ex)) {
                log.warn("Review-account registry refresh failed (DB connection failure, keeping last snapshot): {}",
                        ex.getClass().getSimpleName());
            } else {
                log.error("Review-account registry refresh failed: {}", ex.getClass().getSimpleName(), ex);
            }
            return false;
        }
    }

    /** Transient DB failure while the last good snapshot is under {@link #TRANSIENT_WARN_WINDOW} old. */
    private boolean isShortOutage(RuntimeException ex) {
        Instant last = lastSuccess;
        return last != null
                && TransientDbFailures.isDbConnectionFailure(ex)
                && Duration.between(last, clock.instant()).compareTo(TRANSIENT_WARN_WINDOW) <= 0;
    }

    private static void sleepMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while loading the review-account registry", ex);
        }
    }

    /** Flagged review-provider master ids (immutable, in memory) — bound into discovery SQL. */
    public Set<UUID> reviewMasterIds() {
        return snapshot.masterIds();
    }

    /** Review-salon ids (owner flagged) — bound into discovery SQL for salons. */
    public Set<UUID> reviewSalonIds() {
        return snapshot.salonIds();
    }

    public boolean isReviewAccount(UUID userId) {
        return userId != null && snapshot.userIds().contains(userId);
    }

    public boolean isReviewMaster(UUID masterId) {
        return masterId != null && snapshot.masterIds().contains(masterId);
    }

    public boolean isReviewSalon(UUID salonId) {
        return salonId != null && snapshot.salonIds().contains(salonId);
    }

    public boolean isReviewMasterSlug(String slug) {
        return slug != null && snapshot.masterSlugs().contains(slug.toLowerCase(Locale.ROOT));
    }

    public boolean isReviewSalonSlug(String slug) {
        return slug != null && snapshot.salonSlugs().contains(slug.toLowerCase(Locale.ROOT));
    }

    /** {@code true} when no account is flagged — every hiding check is then a no-op. */
    public boolean isEmpty() {
        Snapshot current = snapshot;
        return current.userIds().isEmpty() && current.masterIds().isEmpty() && current.salonIds().isEmpty();
    }
}
