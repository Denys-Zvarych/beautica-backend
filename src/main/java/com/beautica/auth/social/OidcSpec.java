package com.beautica.auth.social;

import com.beautica.common.security.jwks.JwksKeyCache;
import io.jsonwebtoken.JwtParser;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;

/**
 * B671 (D7, D9) — everything provider-specific the verifier needs, plus the {@link JwtParser} built ONCE from it
 * (RS256 pinned, key located from {@link #keys()}, time from {@link #clock()}). Build one spec per provider at
 * startup, not per request; {@link #withExpectedNonce} derives a per-request variant that shares the parser.
 */
public final class OidcSpec {

    private final Set<String> issuers;
    private final JwksKeyCache keys;
    private final String audience;
    private final Duration maxAge;
    private final String expectedNonce;
    private final Clock clock;
    private final JwtParser parser;
    private final boolean subjectRequired;
    private final boolean expRequired;

    /**
     * @param issuers       accepted {@code iss} values
     * @param keys          the provider's JWKS cache (one per URI)
     * @param audience      the single accepted {@code aud} (this environment's client ID)
     * @param maxAge        the {@code iat} freshness limit
     * @param expectedNonce the required {@code nonce} claim, or null when none is expected
     * @param clock         time source (test seam)
     */
    public OidcSpec(Set<String> issuers, JwksKeyCache keys, String audience, Duration maxAge, String expectedNonce,
                    Clock clock) {
        this(Set.copyOf(issuers), keys, audience, maxAge, expectedNonce, clock,
                OidcIdTokenVerifier.newParser(keys, clock), true, true);
    }

    private OidcSpec(Set<String> issuers, JwksKeyCache keys, String audience, Duration maxAge, String expectedNonce,
                     Clock clock, JwtParser parser, boolean subjectRequired, boolean expRequired) {
        this.subjectRequired = subjectRequired;
        this.expRequired = expRequired;
        this.issuers = issuers;
        this.keys = keys;
        this.audience = audience;
        this.maxAge = maxAge;
        this.expectedNonce = expectedNonce;
        this.clock = clock;
        this.parser = parser;
    }

    /** Same provider, a required nonce; reuses the already-built parser. */
    public OidcSpec withExpectedNonce(String nonce) {
        return new OidcSpec(issuers, keys, audience, maxAge, nonce, clock, parser, subjectRequired, expRequired);
    }

    /** Same provider and parser, a different {@code iat} freshness limit (the AUTH-108 step-up window). */
    public OidcSpec withMaxAge(Duration newMaxAge) {
        return new OidcSpec(issuers, keys, audience, newMaxAge, expectedNonce, clock, parser, subjectRequired,
                expRequired);
    }

    /**
     * B674 (D8): same provider and parser for a JWT that has no top-level {@code sub} (Apple's server-to-server
     * notification carries the subject inside its {@code events} claim); everything else is still required.
     */
    public OidcSpec withoutRequiredSubject() {
        return new OidcSpec(issuers, keys, audience, maxAge, expectedNonce, clock, parser, false, expRequired);
    }

    /**
     * B687 (D3): same provider and parser, {@code exp} optional (still checked when present). Apple's server-to-server
     * notification only; freshness is bounded by {@code iat} and single use by {@code jti}.
     */
    public OidcSpec withoutRequiredExpiry() {
        return new OidcSpec(issuers, keys, audience, maxAge, expectedNonce, clock, parser, subjectRequired, false);
    }

    public Set<String> issuers() {
        return issuers;
    }

    public JwksKeyCache keys() {
        return keys;
    }

    public String audience() {
        return audience;
    }

    public Duration maxAge() {
        return maxAge;
    }

    public String expectedNonce() {
        return expectedNonce;
    }

    public Clock clock() {
        return clock;
    }

    boolean subjectRequired() {
        return subjectRequired;
    }

    boolean expRequired() {
        return expRequired;
    }

    JwtParser parser() {
        return parser;
    }
}
