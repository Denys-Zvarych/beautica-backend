package com.beautica.notification.telegram.account;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;

/**
 * Phase 772 (D23) — {@code POST /api/v1/users/me/telegram/link-token}. {@code url} and {@code expiresAt} are
 * {@code null} when the link already works. No phone, no chat id.
 */
public record AccountTelegramLinkResponse(
        @Schema(types = {"string", "null"}, nullable = true) String url,
        @Schema(types = {"string", "null"}, format = "date-time", nullable = true) Instant expiresAt,
        boolean alreadyLinked) {

    static AccountTelegramLinkResponse linkedAlready() {
        return new AccountTelegramLinkResponse(null, null, true);
    }

    /** The url carries the start token: never in a log line. */
    @Override
    public String toString() {
        return "AccountTelegramLinkResponse[alreadyLinked=" + alreadyLinked + "]";
    }
}
