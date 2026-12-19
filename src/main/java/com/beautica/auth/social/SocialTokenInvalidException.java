package com.beautica.auth.social;

/**
 * B671 (D9) — the ID token failed verification. ONE generic type for every cause (signature, claims, freshness,
 * nonce, format), so a caller cannot become an oracle for which check failed. Carries no token or claim data;
 * B672 maps it to a 401.
 */
public class SocialTokenInvalidException extends RuntimeException {

    public SocialTokenInvalidException() {
        super("social token invalid", null, false, false);
    }
}
