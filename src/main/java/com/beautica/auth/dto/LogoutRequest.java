package com.beautica.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** B687 (D11) — body of {@code POST /auth/logout}: the refresh token of the device signing out. */
public record LogoutRequest(
        @NotBlank(message = "Refresh token is required")
        @Size(max = 512, message = "Refresh token must not exceed 512 characters")
        String refreshToken
) {

    /** The refresh token is a credential — never in a log line. */
    @Override
    public String toString() {
        return "LogoutRequest[refreshToken=***]";
    }
}
