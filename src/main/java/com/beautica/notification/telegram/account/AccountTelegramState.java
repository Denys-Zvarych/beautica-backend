package com.beautica.notification.telegram.account;

/** Phase 772 (D23) — what the app settings row shows: may it be used, and is a working link there. */
public record AccountTelegramState(boolean available, boolean linked) {
}
