package com.beautica.auth.social;

import com.beautica.auth.TokenGenerator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;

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
     * @throws IllegalArgumentException for an ID-token {@code kind}: those go through {@link #firstUseIdToken}
     */
    @Transactional
    public boolean firstUse(ReplayGuardKind kind, String rawValue, Instant expiresAt) {
        if (isIdToken(kind)) {
            throw new IllegalArgumentException("ID-token kind must use firstUseIdToken: " + kind);
        }
        return repository.insertIfAbsentOrExpired(kind.name(), tokenGenerator.hash(rawValue), expiresAt,
                clock.instant()) == 1;
    }

    /**
     * B687 (D1) — single use of an ID token, keyed on the SHA-256 of its decoded signature bytes, never on the token
     * string: base64url has several spellings of the same bytes (unused trailing bits, padding) that all verify. RS256
     * is deterministic per key and input, so the bytes identify the token. RS256 ONLY — a randomised algorithm
     * (ES256, PSS) would make this key useless.
     *
     * @param signature {@code Jws#getDigest()} of the verified token
     * @return {@code true} the first time; {@code false} on a replay
     * @throws IllegalArgumentException for a non-ID-token {@code kind} or missing signature bytes
     */
    @Transactional
    public boolean firstUseIdToken(ReplayGuardKind kind, byte[] signature, Instant expiresAt) {
        if (!isIdToken(kind)) {
            throw new IllegalArgumentException("Not an ID-token kind: " + kind);
        }
        if (signature == null || signature.length == 0) {
            throw new IllegalArgumentException("ID token without signature bytes");
        }
        return repository.insertIfAbsentOrExpired(kind.name(), sha256Hex(signature), expiresAt, clock.instant()) == 1;
    }

    private static boolean isIdToken(ReplayGuardKind kind) {
        return kind == ReplayGuardKind.GOOGLE_ID_TOKEN || kind == ReplayGuardKind.APPLE_ID_TOKEN;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable — JVM is non-compliant", e);
        }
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
