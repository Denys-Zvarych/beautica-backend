package com.beautica.auth.social;

import com.beautica.common.exception.SocialAuthException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * B672 (D16, AUTH-99) — the ONE place a {@link UserIdentity} row is written for a ticket (sign-up, invite accept,
 * link-login): fast pre-checks for a clean 409, and {@code saveAndFlush} so a concurrent claim of the same
 * {@code (provider, sub)} or the same {@code (user, provider)} hits the unique index HERE and becomes a 409, never a
 * 500 at commit. The caller's transaction rolls back afterwards (no orphan {@code users} row, tickets unconsumed).
 */
@Component
public class SocialIdentityLinker {

    static final String PROVIDER_SUBJECT_INDEX = "ux_user_identity_provider_subject";
    static final String USER_PROVIDER_INDEX = "ux_user_identity_user_provider";

    private final UserIdentityRepository identityRepository;
    private final Clock clock;

    public SocialIdentityLinker(UserIdentityRepository identityRepository, Clock clock) {
        this.identityRepository = identityRepository;
        this.clock = clock;
    }

    /**
     * Links the ticket's identity to {@code userId} and stamps its first login.
     *
     * @throws SocialAuthException 409 {@code IDENTITY_IN_USE} / {@code IDENTITY_ALREADY_LINKED}
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UserIdentity link(UUID userId, SocialSignupTicket ticket) {
        if (identityRepository.findByProviderAndSubject(ticket.getProvider(), ticket.getSubject()).isPresent()) {
            throw new SocialAuthException(SocialAuthException.Code.IDENTITY_IN_USE);
        }
        if (identityRepository.existsByUserIdAndProvider(userId, ticket.getProvider())) {
            throw new SocialAuthException(SocialAuthException.Code.IDENTITY_ALREADY_LINKED);
        }
        return linkNewUser(userId, ticket);
    }

    /**
     * Sign-up path: the user was created in this transaction, so it has no identity yet; the pre-checks are skipped
     * and {@code saveAndFlush} maps the unique violations to the same 409s.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UserIdentity linkNewUser(UUID userId, SocialSignupTicket ticket) {
        Instant now = clock.instant();
        UserIdentity identity = UserIdentity.link(userId, ticket.getProvider(), ticket.getSubject(), ticket.getEmail(),
                ticket.isEmailVerified(), ticket.isPrivateEmail(), now);
        identity.recordLogin(ticket.getEmail(), ticket.isEmailVerified(), now);
        return saveClaiming(identity);
    }

    private UserIdentity saveClaiming(UserIdentity identity) {
        try {
            return identityRepository.saveAndFlush(identity);
        } catch (DataIntegrityViolationException e) {
            String cause = String.valueOf(e.getMostSpecificCause().getMessage());
            if (cause.contains(PROVIDER_SUBJECT_INDEX)) {
                throw new SocialAuthException(SocialAuthException.Code.IDENTITY_IN_USE);
            }
            if (cause.contains(USER_PROVIDER_INDEX)) {
                throw new SocialAuthException(SocialAuthException.Code.IDENTITY_ALREADY_LINKED);
            }
            throw e;
        }
    }
}
