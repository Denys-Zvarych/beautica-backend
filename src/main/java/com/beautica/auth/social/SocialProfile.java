package com.beautica.auth.social;

import java.time.Instant;

/**
 * B671 — what a verified provider token says about the person, provider-agnostic (Apple in B674 reuses it).
 * {@code email} is a display snapshot, never an account key (D2). Name fields and email may be null.
 */
public record SocialProfile(SocialProvider provider, String subject, String email, boolean emailVerified,
                            String givenName, String familyName, String fullName, Instant issuedAt,
                            Instant expiresAt, byte[] tokenSignature) {

    /** A profile with no token behind it (no signature bytes): it cannot pass the ID-token replay guard. */
    public SocialProfile(SocialProvider provider, String subject, String email, boolean emailVerified, String givenName,
                         String familyName, String fullName, Instant issuedAt, Instant expiresAt) {
        this(provider, subject, email, emailVerified, givenName, familyName, fullName, issuedAt, expiresAt, null);
    }

    /**
     * The ONLY valid {@code expires_at} for the replay-guard row of this token (D6, B671 I4): {@code exp} plus the
     * verifier's skew, because the verifier still accepts the token that long after {@code exp}.
     */
    public Instant replayGuardExpiry() {
        return expiresAt.plusSeconds(OidcIdTokenVerifier.CLOCK_SKEW_SECONDS);
    }

    /** Provider only: the subject, email and names are PII-class and never reach a log line. */
    @Override
    public String toString() {
        return "SocialProfile[provider=" + provider + "]";
    }
}
