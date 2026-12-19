package com.beautica.auth.social;

/** B671 (D4) — what a replay-guard row remembers; the same hash under another kind is a different entry. */
public enum ReplayGuardKind {
    GOOGLE_ID_TOKEN,
    APPLE_ID_TOKEN,
    APPLE_NONCE,
    APPLE_EVENT
}
