package com.beautica.auth.social;

import java.time.Instant;

/**
 * B671 — what a verified provider token says about the person, provider-agnostic (Apple in B674 reuses it).
 * {@code email} is a display snapshot, never an account key (D2). Name fields and email may be null.
 */
public record SocialProfile(SocialProvider provider, String subject, String email, boolean emailVerified,
                            String givenName, String familyName, String fullName, Instant issuedAt,
                            Instant expiresAt) {
}
