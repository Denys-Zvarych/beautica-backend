package com.beautica.user.security;

import com.beautica.auth.LoginFailureLimiter;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * B689 (D16) — every wrong password at the identity step-up of one ACCOUNT, from any network. A guess is claimed
 * before BCrypt and settled after it, so parallel requests share the same {@value LoginFailureLimiter#MAX_FAILURES}
 * guesses per window.
 *
 * <p>Only a failure restarts the window: the live count is computed from the stored instant, so neither a claim nor a
 * correct password moves it. Once at the cap, only a session signed in afterwards gets a check, one at a time.
 *
 * <p>Every transition is one {@code compute} on the entry. In memory (single instance), as AUTH-D19.
 */
final class StepUpAttemptGate {

    enum Claim {
        ADMITTED,
        /** No check now: every remaining guess is being checked right now. */
        REFUSED,
        /** The session is older than the cap, which ended it. */
        SESSION_ENDED
    }

    private static final int CAP = LoginFailureLimiter.MAX_FAILURES;
    private static final long MAX_TRACKED_ACCOUNTS = 100_000;

    private record Entry(int failures, Instant lastFailureAt, int inFlight, Instant cappedAt) {

        private static final Entry EMPTY = new Entry(0, null, 0, null);
    }

    private final Clock clock;
    private final Cache<UUID, Entry> entries;

    StepUpAttemptGate(Clock clock) {
        this.clock = clock;
        Ticker ticker = () -> TimeUnit.MILLISECONDS.toNanos(clock.millis());
        // Clean-up only: the window itself is read from lastFailureAt.
        this.entries = Caffeine.newBuilder()
                .maximumSize(MAX_TRACKED_ACCOUNTS)
                .expireAfterWrite(LoginFailureLimiter.LOCK_WINDOW)
                .ticker(ticker)
                .build();
    }

    /** Claims one password check. Every {@link Claim#ADMITTED} must be followed by one {@link #settle}. */
    Claim claim(UUID userId, Instant tokenIssuedAt) {
        Claim[] claim = new Claim[1];
        entries.asMap().compute(userId, (key, stored) -> {
            Entry entry = live(stored);
            if (entry.failures() < CAP) {
                claim[0] = entry.failures() + entry.inFlight() < CAP ? Claim.ADMITTED : Claim.REFUSED;
            } else if (tokenIssuedAt.isBefore(entry.cappedAt())) {
                claim[0] = Claim.SESSION_ENDED;
            } else {
                claim[0] = entry.inFlight() == 0 ? Claim.ADMITTED : Claim.REFUSED;
            }
            if (claim[0] != Claim.ADMITTED) {
                return stored;
            }
            return new Entry(entry.failures(), entry.lastFailureAt(), entry.inFlight() + 1, entry.cappedAt());
        });
        return claim[0];
    }

    /**
     * Gives an admitted claim back. A failure counts and restarts the window; a match changes nothing else.
     *
     * @return {@code true} when this failure leaves the account at the cap
     */
    boolean settle(UUID userId, boolean matched) {
        boolean[] atCap = new boolean[1];
        entries.asMap().compute(userId, (key, stored) -> {
            Entry entry = live(stored);
            int inFlight = Math.max(0, entry.inFlight() - 1);
            if (matched) {
                return new Entry(entry.failures(), entry.lastFailureAt(), inFlight, entry.cappedAt());
            }
            int failures = Math.min(entry.failures() + 1, CAP);
            Instant now = clock.instant();
            atCap[0] = failures == CAP;
            // Microseconds: the precision of users.tokens_valid_after, which the session end compares with it.
            return new Entry(failures, now, inFlight, atCap[0] ? now.truncatedTo(ChronoUnit.MICROS) : null);
        });
        return atCap[0];
    }

    /** Read-only. */
    boolean isCapped(UUID userId) {
        return live(entries.getIfPresent(userId)).failures() >= CAP;
    }

    /** Read-only: when the account reached the cap, empty while it is below it. */
    Optional<Instant> cappedAt(UUID userId) {
        Entry entry = live(entries.getIfPresent(userId));
        return entry.failures() >= CAP ? Optional.of(entry.cappedAt()) : Optional.empty();
    }

    private Entry live(Entry stored) {
        if (stored == null) {
            return Entry.EMPTY;
        }
        if (stored.lastFailureAt() != null
                && !clock.instant().isBefore(stored.lastFailureAt().plus(LoginFailureLimiter.LOCK_WINDOW))) {
            return new Entry(0, null, stored.inFlight(), null);
        }
        return stored;
    }
}
