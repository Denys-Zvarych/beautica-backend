package com.beautica.auth.social.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

/**
 * B673 (D3, AUTH-108) — body of {@code POST /users/me/identities/{provider}/unlink}: the step-up proof only —
 * {@code currentPassword} when the account has a password, else a fresh {@code reauthToken}. Checked by
 * {@code ReauthCheck}; a missing proof is the same 400 as a wrong one.
 */
public record UnlinkIdentityRequest(
        @Size(max = 128, message = "Password must not exceed 128 characters")
        String currentPassword,

        @Valid
        ReauthTokenDto reauthToken
) {

    /** Credentials — never in a log line. */
    @Override
    public String toString() {
        return "UnlinkIdentityRequest[]";
    }
}
