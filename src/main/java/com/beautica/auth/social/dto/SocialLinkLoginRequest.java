package com.beautica.auth.social.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * B672 (D5) — body of {@code POST /api/v1/auth/social/link-login}: an existing-account social ticket plus the
 * account's own login identifier and password (same rules as {@code LoginRequest}).
 */
public record SocialLinkLoginRequest(
        @NotBlank(message = "Social ticket is required")
        @Size(max = 128, message = "Social ticket is invalid")
        String socialTicket,

        @NotBlank(message = "Identifier is required")
        @Size(max = 255, message = "Identifier must not exceed 255 characters")
        @Pattern(regexp = "^[^\\p{Cntrl}]*$", message = "Identifier must not contain control characters")
        String identifier,

        @NotBlank(message = "Password is required")
        @Size(max = 128, message = "Password must not exceed 128 characters")
        String password
) {

    /** The ticket, the identifier (PII) and the password must never reach a log line. */
    @Override
    public String toString() {
        return "SocialLinkLoginRequest[]";
    }
}
