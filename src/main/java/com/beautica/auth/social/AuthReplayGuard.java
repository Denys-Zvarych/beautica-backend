package com.beautica.auth.social;

import com.beautica.auth.TokenGenerator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

/**
 * B671 (D4) — single-use guard for ID tokens, Apple nonces and Apple events. A DB table, so it survives restarts and
 * works across replicas; entries are scoped by {@link ReplayGuardKind} and an expired row never counts. The value is
 * stored as its SHA-256 hex ({@link TokenGenerator#hash}), never raw.
 */
@Service
public class AuthReplayGuard {

    private final AuthReplayGuardRepository repository;
    private final TokenGenerator tokenGenerator;
    private final Clock clock;

    public AuthReplayGuard(AuthReplayGuardRepository repository, TokenGenerator tokenGenerator, Clock clock) {
        this.repository = repository;
        this.tokenGenerator = tokenGenerator;
        this.clock = clock;
    }

    /**
     * Remembers {@code rawValue} until {@code expiresAt}.
     *
     * @return {@code true} the first time (also when only an expired entry existed); {@code false} on a replay
     */
    @Transactional
    public boolean firstUse(ReplayGuardKind kind, String rawValue, Instant expiresAt) {
        return repository.insertIfAbsentOrExpired(kind.name(), tokenGenerator.hash(rawValue), expiresAt,
                clock.instant()) == 1;
    }

    /**
     * Redeems a value remembered by {@link #firstUse} (e.g. an Apple nonce issued earlier).
     *
     * @return {@code true} exactly once while unexpired; {@code false} when unknown, used or expired
     */
    @Transactional
    public boolean consume(ReplayGuardKind kind, String rawValue) {
        return repository.deleteLive(kind.name(), tokenGenerator.hash(rawValue), clock.instant()) == 1;
    }
}
