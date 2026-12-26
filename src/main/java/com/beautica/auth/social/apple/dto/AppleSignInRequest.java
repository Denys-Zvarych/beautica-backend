package com.beautica.auth.social.apple.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * B674 (D1, D3, D4) — body of {@code POST /auth/social/apple}. The token, nonce and code have no format
 * {@code @Pattern}: every malformed or missing value must reach the verifier and get the one 401 (a missing
 * {@code rawNonce} is a 401 too, not a distinguishable 400). {@code @Size} bounds the work. The names are only sent on
 * Apple's first authorization; they are bounded here and clamped to the 100-code-point column before storage (B687).
 */
public record AppleSignInRequest(
        @NotBlank(message = "Token is required")
        @Size(max = 8192, message = "Token is too long")
        String identityToken,

        @Size(max = 2048, message = "Code is too long")
        String authorizationCode,

        @Size(max = 256, message = "Nonce is too long")
        String rawNonce,

        @Size(max = 512, message = "Name is too long")
        String givenName,

        @Size(max = 512, message = "Name is too long")
        String familyName
) {

    /** Credentials — never in a log line. */
    @Override
    public String toString() {
        return "AppleSignInRequest[]";
    }
}
