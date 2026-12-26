package com.beautica.auth.social.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * B672 — body of {@code POST /api/v1/auth/social/google}. The ID token is checked by the verifier, never by a
 * format {@code @Pattern}: every malformed token must reach it and get the one byte-identical 401 (D6), not a
 * distinguishable validation 400. {@code @Size} bounds the work; it matches the verifier's own cap.
 */
public record GoogleSignInRequest(
        @NotBlank(message = "Token is required")
        @Size(max = 8192, message = "Token is too long")
        String idToken
) {

    /** A credential — never in a log line. */
    @Override
    public String toString() {
        return "GoogleSignInRequest[]";
    }
}
