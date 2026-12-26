package com.beautica.auth.social.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * B673 (D2, AUTH-108) — body of {@code POST /users/me/identities/google}: the fresh Google ID token to link plus the
 * step-up proof — {@code currentPassword} when the account has a password, else {@code reauthToken} (a fresh token of
 * an already linked provider). Which one is required is decided by {@code ReauthCheck}, so neither is {@code @NotNull}
 * here. The ID token has no format {@code @Pattern}: a malformed token must reach the verifier and get the one 400
 * {@code SOCIAL_TOKEN_INVALID}.
 */
public record LinkIdentityRequest(
        @NotBlank(message = "Token is required")
        @Size(max = 8192, message = "Token is too long")
        String idToken,

        @Size(max = 128, message = "Password must not exceed 128 characters")
        String currentPassword,

        @Valid
        ReauthTokenDto reauthToken
) {

    /** Credentials — never in a log line. */
    @Override
    public String toString() {
        return "LinkIdentityRequest[]";
    }
}
