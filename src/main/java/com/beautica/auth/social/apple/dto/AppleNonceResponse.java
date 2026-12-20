package com.beautica.auth.social.apple.dto;

import java.time.Instant;

/** B674 (D1) — {@code data} of {@code POST /auth/social/apple/nonce}: the raw nonce (base64url) and its expiry. */
public record AppleNonceResponse(String nonce, Instant expiresAt) {

    /** A credential — never in a log line. */
    @Override
    public String toString() {
        return "AppleNonceResponse[]";
    }
}
