package com.beautica.user;

import com.beautica.auth.social.ProviderRevocationQueue;
import com.beautica.auth.social.UserIdentity;
import com.beautica.auth.social.UserIdentityRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * B673 (D6, SUP-79) — the one hook the three account-deletion services call INSIDE their deletion transaction, BEFORE
 * the {@code users} row is deleted. The identity rows themselves go through {@code ON DELETE CASCADE} (V278).
 *
 * <p>B674 (D7): each Apple identity holding a refresh token is put on the revocation queue in this same transaction
 * (Google holds no server-side token). An unreadable token is logged and skipped, never a reason to keep the account
 * ("a revocation never blocks a delete"); a database failure still rolls the whole deletion back (BQ-Q3): never a
 * deleted account whose provider token was neither revoked nor queued. Ids and counts only in the log, never a
 * subject or an email.
 */
@Component
public class AccountIdentityCleanup {

    private static final Logger log = LoggerFactory.getLogger(AccountIdentityCleanup.class);

    private final UserIdentityRepository identityRepository;
    private final ProviderRevocationQueue revocationQueue;

    public AccountIdentityCleanup(UserIdentityRepository identityRepository, ProviderRevocationQueue revocationQueue) {
        this.identityRepository = identityRepository;
        this.revocationQueue = revocationQueue;
    }

    /** Call with the user row already locked, in the deletion transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeUserDelete(UUID userId) {
        List<UserIdentity> identities = identityRepository.findAllByUserId(userId);
        identities.forEach(revocationQueue::enqueueForIdentity);
        log.info("Account deletion: user {} has {} linked sign-in identity(ies), removed with the account",
                userId, identities.size());
    }
}
