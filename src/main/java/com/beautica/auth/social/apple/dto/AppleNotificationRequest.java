package com.beautica.auth.social.apple.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** B674 (D8) — body of {@code POST /auth/apple/notifications}: Apple's signed event JWT. */
public record AppleNotificationRequest(
        @NotBlank(message = "payload is required")
        @Size(max = 8192, message = "payload is too long")
        String payload
) {

    @Override
    public String toString() {
        return "AppleNotificationRequest[]";
    }
}
