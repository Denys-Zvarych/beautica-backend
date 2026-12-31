package com.beautica.notification.telegram.account;

import java.util.Objects;
import java.util.UUID;

/**
 * Phase 772 — outcome of a contact share that answers a waiting account token.
 *
 * @param userId         set on {@code LINKED}
 * @param bookingId      on {@code LINKED} and {@code MISMATCH}: the page the token came from, {@code null} for the app
 *                       settings
 * @param replacedChatId on {@code LINKED}: the account's previous chat, to be told; {@code null} when none
 */
public record AccountProof(Result result, UUID userId, UUID bookingId, Long replacedChatId) {

    public enum Result {
        LINKED,
        MISMATCH,
        NOT_OWN_CONTACT,
        /** Used, expired or foreign token; role off; account inactive. */
        INVALID,
        /** The waiting token went away before the lock. */
        NO_PENDING
    }

    public AccountProof {
        Objects.requireNonNull(result, "result");
    }

    static AccountProof of(Result result) {
        return new AccountProof(result, null, null, null);
    }

    /** D27 — the token came from the app settings; meaningful on {@code LINKED} and {@code MISMATCH} only. */
    public boolean fromSettings() {
        return bookingId == null;
    }

    /** No ids in a log line. */
    @Override
    public String toString() {
        return "AccountProof[result=" + result + "]";
    }
}
