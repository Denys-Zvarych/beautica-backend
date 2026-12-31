package com.beautica.notification.telegram.account;

/** Phase 772 (D23) — {@code GET /api/v1/users/me/telegram}. No phone, no chat id. */
public record AccountTelegramStatusResponse(boolean available, boolean linked) {
}
