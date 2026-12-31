package com.beautica.notification.telegram.account;

import com.beautica.notification.telegram.link.ClaimResult;

import java.util.Objects;

/**
 * Phase 772 — outcome of a "Start" with an account token.
 *
 * @param fromSettings on {@code CLAIMED}: the token was made in the app settings, not on a booking page (D27)
 */
public record AccountClaim(ClaimResult result, boolean fromSettings) {

    public AccountClaim {
        Objects.requireNonNull(result, "result");
    }

    static AccountClaim of(ClaimResult result) {
        return new AccountClaim(result, false);
    }
}
