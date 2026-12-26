package com.beautica.auth.social;

import java.time.Instant;
import java.util.Map;

/**
 * B671 — an ID token that passed {@link OidcIdTokenVerifier}. {@code claims} is an unmodifiable copy for the
 * provider-specific mappers; it is never logged.
 */
public record VerifiedIdToken(String subject, Instant issuedAt, Instant expiresAt, Map<String, Object> claims,
                              byte[] signature) {

    /** No signature bytes (claims-only use); such a token cannot be put on the ID-token replay guard. */
    public VerifiedIdToken(String subject, Instant issuedAt, Instant expiresAt, Map<String, Object> claims) {
        this(subject, issuedAt, expiresAt, claims, null);
    }

    /** Never the subject or the claims. */
    @Override
    public String toString() {
        return "VerifiedIdToken[]";
    }

    public VerifiedIdToken {
        claims = Map.copyOf(claims);
    }

    /**
     * The ONLY valid {@code expires_at} for a {@code GOOGLE_ID_TOKEN} / {@code APPLE_ID_TOKEN} replay-guard row:
     * {@code exp} plus the verifier's clock skew. The verifier still accepts the token that long after {@code exp}, so
     * a guard row that expired at {@code exp} would let a replay through in the skew window. Never called for a server
     * notification, the one token that may have no {@code exp}.
     */
    public Instant replayGuardExpiry() {
        return expiresAt.plusSeconds(OidcIdTokenVerifier.CLOCK_SKEW_SECONDS);
    }

    /** The claim as a string, or null when absent or not a string. */
    public String stringClaim(String name) {
        return claims.get(name) instanceof String s ? s : null;
    }
}
