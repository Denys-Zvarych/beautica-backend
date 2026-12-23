package com.beautica.auth.social;

import com.beautica.auth.AuthResponseBuilder;
import com.beautica.auth.AuthService;
import com.beautica.auth.dto.AuthResponse;
import com.beautica.auth.dto.LoginRequest;
import com.beautica.auth.social.dto.SocialLinkLoginRequest;
import com.beautica.common.exception.InvalidCredentialsException;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import com.beautica.user.security.ContactChangeNotifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Objects;
import java.util.UUID;

/**
 * B672 (D5, D14, D16, AUTH-102) — {@code POST /auth/social/link-login}: prove the password of the account an
 * {@code ACCOUNT_EXISTS} ticket is bound to, then link the provider identity and sign in. Two short transactions with
 * BCrypt between them, so it never holds the ticket row lock or a pool connection:
 *
 * <ol>
 *   <li>lock the ticket (purpose ACCOUNT_EXISTS, live), check its provider's flag and RESERVE one password attempt
 *       ({@code failed_attempts + 1}); once the cap (5) is reached the ticket is the fixed invalid-ticket error, so a
 *       parallel burst cannot exceed it and the TTL expires the ticket;</li>
 *   <li>NO transaction: the exact AUTH-08 credential check ({@link AuthService#verifyCredentials}: shared lockout,
 *       dummy-hash timing, same 401), bound to the ticket's {@code matched_user_id}. A wrong password — or the right
 *       password of another account — just rethrows the 401; its attempt is already counted;</li>
 *   <li>re-lock + consume the ticket (re-validating it under the lock), then identity link (409 checks), security
 *       notice, tokens. Two concurrent successes consume the ticket once.</li>
 * </ol>
 * A 409 / 403 in the last step rolls back and leaves the ticket redeemable (its reservation stays counted).
 */
@Service
public class SocialLinkLoginService {

    private final SocialSignupTicketService ticketService;
    private final SocialProviderGate gate;
    private final AuthService authService;
    private final SocialIdentityLinker identityLinker;
    private final ContactChangeNotifier contactChangeNotifier;
    private final AuthResponseBuilder authResponseBuilder;
    private final TransactionTemplate tx;
    private final UserRepository userRepository;
    private final ProviderEmailAdopter providerEmailAdopter;

    private record Linked(AuthResponse auth, SocialProvider provider) {
    }

    public SocialLinkLoginService(SocialSignupTicketService ticketService, SocialProviderGate gate,
                                  AuthService authService, SocialIdentityLinker identityLinker,
                                  ContactChangeNotifier contactChangeNotifier,
                                  AuthResponseBuilder authResponseBuilder, UserRepository userRepository,
                                  PlatformTransactionManager txManager, ProviderEmailAdopter providerEmailAdopter) {
        this.providerEmailAdopter = providerEmailAdopter;
        this.userRepository = userRepository;
        this.tx = new TransactionTemplate(txManager);
        this.ticketService = ticketService;
        this.gate = gate;
        this.authService = authService;
        this.identityLinker = identityLinker;
        this.contactChangeNotifier = contactChangeNotifier;
        this.authResponseBuilder = authResponseBuilder;
    }

    /**
     * BCrypt runs OUTSIDE any transaction (like {@code AuthService.login}); the ticket row lock and a pool connection
     * are held only by the two short transactions around it, and each re-validates the ticket under the lock, so two
     * concurrent link-logins still consume it once.
     *
     * @param clientKey the AUTH-D27 (e) client key, as for {@code /auth/login}
     * @throws SocialTicketInvalidException 400; {@link InvalidCredentialsException} 401 (wrong password / wrong
     *         account / locked / inactive); {@code SocialAuthException} 403 provider off, 409 identity conflicts
     */
    public AuthResponse linkLogin(SocialLinkLoginRequest request, String clientKey) {
        UUID matchedUserId = tx.execute(status -> {
            SocialSignupTicket ticket = ticketService.lock(request.socialTicket(), SocialTicketPurpose.ACCOUNT_EXISTS, null);
            gate.requireEnabled(ticket.getProvider());
            ticketService.reserveAttempt(ticket);
            return ticket.getMatchedUserId();
        });

        // BCrypt, no transaction. A wrong password just throws the 401: its attempt was reserved in step 1.
        LoginRequest login = new LoginRequest(null, request.password(), request.identifier());
        AuthService.VerifiedCredentials verified = authService.verifyCredentials(login, clientKey, matchedUserId);
        authService.resetLoginFailures(verified.lockKey(), clientKey);

        Linked linked = tx.execute(status -> {
            // B687 (D10): users row first (the lock reset-password, unlink and the deletions take), then the password
            // checked above must still be the stored one — else the same 401, and the ticket stays usable.
            User user = lockWithUnchangedPassword(verified);
            // consume() locks and re-validates the ticket; a refusal below rolls the consume back
            SocialSignupTicket ticket = ticketService.consume(request.socialTicket(), SocialTicketPurpose.ACCOUNT_EXISTS, null);
            gate.requireEnabled(ticket.getProvider());
            UserIdentity identity = identityLinker.link(user.getId(), ticket);
            contactChangeNotifier.identityLinked(user, identity.getProvider(), identity.getEmail());
            return new Linked(authResponseBuilder.buildAuthResponse(user), identity.getProvider());
        });
        // B689 (D4): after the link is committed; it never fails the sign-in.
        ProviderEmailAdopter.Adoption adoption = providerEmailAdopter.adopt(
                linked.auth().userId(), linked.provider(), ProviderEmailAdopter.Mode.LINK_LOGIN);
        return adoption.adopted() ? linked.auth().withEmail(adoption.email()) : linked.auth();
    }

    private User lockWithUnchangedPassword(AuthService.VerifiedCredentials verified) {
        return userRepository.findByIdForUpdate(verified.user().getId())
                .filter(user -> user.isActive() && Objects.equals(user.getPasswordHash(), verified.passwordHash()))
                .orElseThrow(() -> new InvalidCredentialsException());
    }
}
