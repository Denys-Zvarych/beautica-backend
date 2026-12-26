package com.beautica.auth.social.dto;

import com.beautica.auth.social.SocialProvider;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * B672 (D8, AUTH-108) — the provider ID token an account with no password sends instead of {@code currentPassword}.
 * Optional on every request that carries it; the token is checked by {@code ReauthCheck}, so no format
 * {@code @Pattern} here (a malformed token is the same 400 {@code REAUTH_INVALID} as a stale one).
 */
public record ReauthTokenDto(
        @NotNull(message = "Provider is required")
        SocialProvider provider,
        @NotBlank(message = "Token is required")
        @Size(max = 8192, message = "Token is too long")
        String token
) {

    /** A credential — never in a log line. */
    @Override
    public String toString() {
        return "ReauthTokenDto[provider=" + provider + "]";
    }
}
