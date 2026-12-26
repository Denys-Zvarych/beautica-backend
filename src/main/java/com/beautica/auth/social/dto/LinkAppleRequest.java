package com.beautica.auth.social.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * B674 (AUTH-105, AUTH-109) — body of {@code POST /users/me/identities/apple}: the Apple identity token, its
 * authorization code and the raw nonce, plus the same step-up proof as the Google link. Which proof is required is
 * decided by {@code ReauthCheck}; the token, nonce and code are checked by the Apple verifier (a bad one is the one 400
 * {@code SOCIAL_TOKEN_INVALID}, so they carry no format {@code @Pattern}).
 */
public record LinkAppleRequest(
        @NotBlank(message = "Token is required")
        @Size(max = 8192, message = "Token is too long")
        String identityToken,

        @Size(max = 2048, message = "Code is too long")
        String authorizationCode,

        @Size(max = 256, message = "Nonce is too long")
        String rawNonce,

        @Size(max = 128, message = "Password must not exceed 128 characters")
        String currentPassword,

        @Valid
        ReauthTokenDto reauthToken
) {

    /** Credentials — never in a log line. */
    @Override
    public String toString() {
        return "LinkAppleRequest[]";
    }
}
