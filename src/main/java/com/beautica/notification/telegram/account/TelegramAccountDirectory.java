package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;

import java.util.Optional;
import java.util.UUID;

/**
 * Phase 772 — the facts about an account the Telegram link needs, and its row lock. Port; the adapter lives in
 * {@code user/} so this package never reaches into the user repository.
 */
public interface TelegramAccountDirectory {

    Optional<Account> find(UUID userId);

    /**
     * {@link #find} holding the user row {@code FOR NO KEY UPDATE} under a transaction-local 3 s
     * {@code lock_timeout} (D22). Needs a caller transaction. Several users are locked in id order by the caller.
     */
    Optional<Account> lock(UUID userId);

    /**
     * @param verifiedPhone the current verified phone, {@code null} when none. Personal data: never logged
     */
    record Account(UUID userId, Role role, boolean active, String verifiedPhone, boolean reviewAccount) {

        /** Redacted: no user id or phone in a log line. */
        @Override
        public String toString() {
            return "Account[role=" + role + ", active=" + active + "]";
        }
    }
}
