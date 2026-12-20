package com.beautica.user;

import com.beautica.auth.social.UserIdentityRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * B673 (D6, SUP-79) — the one hook the three account-deletion services call INSIDE their deletion transaction, BEFORE
 * the {@code users} row is deleted. The identity rows themselves go through {@code ON DELETE CASCADE} (V278).
 *
 * <p>Today it only counts and logs: Google holds no server-side token. B674 enqueues the Apple token revocations here
 * (and in unlink). A throwing hook rolls the whole deletion back (BQ-Q3): never a deleted account whose provider token
 * was neither revoked nor queued. Ids and counts only in the log, never a subject or an email.
 */
@Component
public class AccountIdentityCleanup {

    private static final Logger log = LoggerFactory.getLogger(AccountIdentityCleanup.class);

    private final UserIdentityRepository identityRepository;

    public AccountIdentityCleanup(UserIdentityRepository identityRepository) {
        this.identityRepository = identityRepository;
    }

    /** Call with the user row already locked, in the deletion transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeUserDelete(UUID userId) {
        long identities = identityRepository.countByUserId(userId);
        log.info("Account deletion: user {} has {} linked sign-in identity(ies), removed with the account",
                userId, identities);
    }
}
