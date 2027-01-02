package com.beautica.notification.service;

/** B516 (AUTH-D19) — which account contact a security-notice email is about; selects its subject and copy. */
public enum ContactChangeKind {
    /** The verified phone was changed (sent to the account's confirmed email). */
    PHONE,
    /** The notifications email was changed (sent to the PREVIOUS confirmed email). */
    EMAIL,
    /** AUTH-D26 (a) — the password was reset (sent to the account's confirmed email); no new value is shown. */
    PASSWORD,
    /** B672 (D14, AUTH-117) — a sign-in provider was linked to the account (sent to the confirmed email). */
    IDENTITY_LINKED,
    /** B672 (D14, AUTH-117) — a sign-in provider was unlinked from the account (sent to the confirmed email). */
    IDENTITY_UNLINKED,
    /** B689 (D16) — every session ended after too many wrong passwords (sent to the confirmed email); no value. */
    STEP_UP_LOCKOUT,
    /** Phase 772 (D11) — a Telegram chat was linked to the account (sent from the outbox to the confirmed email). */
    TELEGRAM_LINKED
}
