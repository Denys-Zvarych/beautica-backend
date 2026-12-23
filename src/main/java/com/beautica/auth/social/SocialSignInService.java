package com.beautica.auth.social;

import com.beautica.auth.AuthResponseBuilder;
import com.beautica.auth.dto.AuthResponse;
import com.beautica.auth.social.dto.SocialSignInResponse;
import com.beautica.common.exception.InvalidCredentialsException;
import com.beautica.common.util.ContactMask;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

/**
 * B672 (D1, D4a, D6, D11, AUTH-101 / AUTH-102) — the provider-neutral core of {@code POST /auth/social/{provider}}
 * (B674 reuses it for Apple). The provider token was already verified by the caller; this decides the outcome:
 *
 * <ol>
 *   <li>replay guard: the token is single use ({@code firstUse} AFTER full verification, expiring at
 *       {@code exp + skew}, D6) — a replay is a 401;</li>
 *   <li>a linked {@code (provider, sub)} signs in (inactive account: the same 401 as password login, D11);</li>
 *   <li>otherwise a provider-verified email equal to a CONFIRMED account email → an {@code ACCOUNT_EXISTS} ticket
 *       bound to that account; anything else → a {@code SIGNUP} ticket. Nothing is created or linked here.</li>
 * </ol>
 * Email is never an account key: only the exact, case-insensitive, verified-vs-confirmed match above is looked up.
 */
@Service
public class SocialSignInService {

    private final AuthReplayGuard replayGuard;
    private final UserIdentityRepository identityRepository;
    private final UserRepository userRepository;
    private final SocialSignupTicketService ticketService;
    private final AuthResponseBuilder authResponseBuilder;
    private final Clock clock;

    public SocialSignInService(AuthReplayGuard replayGuard, UserIdentityRepository identityRepository,
                               UserRepository userRepository, SocialSignupTicketService ticketService,
                               AuthResponseBuilder authResponseBuilder, Clock clock) {
        this.replayGuard = replayGuard;
        this.identityRepository = identityRepository;
        this.userRepository = userRepository;
        this.ticketService = ticketService;
        this.authResponseBuilder = authResponseBuilder;
        this.clock = clock;
    }

    /**
     * @param profile the verified provider identity, carrying its token's signature bytes
     * @param guard   which replay-guard namespace the token belongs to
     * @throws SocialTokenInvalidException 401 on a replayed token
     * @throws InvalidCredentialsException 401 for an inactive account (as password login)
     */
    @Transactional
    public SocialSignInResponse signIn(SocialProfile profile, ReplayGuardKind guard) {
        return signIn(profile, guard, SocialSignInExtras.NONE);
    }

    /**
     * B674: as above for Apple — the relay flag and the sealed refresh token ride on the ticket / the linked identity.
     * A private-relay address never matches an account email (it is not a mailbox the user typed).
     *
     * <p>B687 (D10): a linked sign-in takes the {@code users} row lock (the one unlink, reset-password, logout and the
     * deletions take — users first, then identity) and re-reads the identity under it, so no token is ever issued for a
     * link or an account that a concurrent session end has just removed.
     */
    @Transactional
    public SocialSignInResponse signIn(SocialProfile profile, ReplayGuardKind guard, SocialSignInExtras extras) {
        // Scalar pre-read: an entity loaded here would be served stale by the re-read under the lock.
        Optional<User> locked = identityRepository
                .findUserIdByProviderAndSubject(profile.provider(), profile.subject())
                .flatMap(userRepository::findByIdForUpdate);
        if (!replayGuard.firstUseIdToken(guard, profile.tokenSignature(), profile.replayGuardExpiry())) {
            throw new SocialTokenInvalidException(SocialTokenInvalidException.Reason.REPLAY);
        }
        if (locked.isEmpty()) {
            return newIdentityOutcome(profile, extras);
        }
        User user = locked.get();
        Optional<UserIdentity> identity = identityRepository
                .findByProviderAndSubject(profile.provider(), profile.subject())
                .filter(found -> found.getUserId().equals(user.getId()));
        return identity.isPresent()
                ? signInLinked(user, identity.get(), profile, extras)
                : newIdentityOutcome(profile, extras);
    }

    private SocialSignInResponse signInLinked(User user, UserIdentity identity, SocialProfile profile,
                                              SocialSignInExtras extras) {
        if (!user.isActive()) {
            throw new InvalidCredentialsException();
        }
        // AUTH-E07: the provider's current email is a display snapshot only; users.email is never touched.
        Instant now = clock.instant();
        if (identity.needsLoginRecord(profile.email(), profile.emailVerified(), now)) {
            identity.recordLogin(profile.email(), profile.emailVerified(), now);
        }
        if (extras.refreshTokenEnc() != null) {
            // The old token is intentionally NOT revoked: Apple's revoke ends the whole authorization, which would kill
            // the grant the new token was just issued under (ruling, B674 replaceAppleRefreshToken INFO).
            identity.replaceAppleRefreshToken(extras.refreshTokenEnc(), extras.appleClientId(), now);
        }
        AuthResponse auth = authResponseBuilder.buildAuthResponse(user);
        return SocialSignInResponse.signedIn(auth);
    }

    private SocialSignInResponse newIdentityOutcome(SocialProfile profile, SocialSignInExtras extras) {
        SocialTicketIdentity identity = SocialTicketIdentity.of(profile, extras);
        String maskedEmail = ContactMask.email(profile.email());
        Optional<User> match = extras.privateEmail() ? Optional.empty() : confirmedAccountWithEmail(profile);
        if (match.isPresent()) {
            String ticket = ticketService.issueAccountExists(identity, match.get().getId());
            return SocialSignInResponse.accountExists(ticket, maskedEmail);
        }
        String ticket = ticketService.issueSignup(identity);
        return SocialSignInResponse.signupRequired(ticket, SuggestedName.of(profile), maskedEmail);
    }

    /**
     * D4a — only when the provider says {@code email_verified=true}; matched against {@code users.email} rows that are
     * themselves confirmed. Stored emails are lower-case (every writer normalises), so the lower-cased lookup is
     * exact and case-insensitive; a plus-tag is a different address.
     */
    private Optional<User> confirmedAccountWithEmail(SocialProfile profile) {
        if (!profile.emailVerified() || profile.email() == null || profile.email().isBlank()) {
            return Optional.empty();
        }
        String email = profile.email().strip().toLowerCase(Locale.ROOT);
        return userRepository.findByEmail(email).filter(User::hasConfirmedEmail);
    }
}
