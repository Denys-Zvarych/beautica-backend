package com.beautica.auth.social;

import com.beautica.auth.PhoneRegistrationService;
import com.beautica.auth.Role;
import com.beautica.auth.dto.AuthResponse;
import com.beautica.auth.social.dto.SocialRegisterRequest;
import com.beautica.common.exception.BusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * B672 (D3, D13, D16, AUTH-101) — {@code POST /auth/social/register}: a social sign-up with the phone proven by SMS
 * code. REUSE-FIRST: the account is created by {@link PhoneRegistrationService#register} exactly as for a password
 * registration (registration-ticket consume, free-phone check, {@code saveClaimingPhone}, consent stamp, guest
 * booking attach, independent-master profile, tokens) with a {@code null} password hash; this service only adds the
 * social-ticket consume and the identity row.
 *
 * <p>ONE transaction: any failure — registration ticket, taken phone, identity race — rolls back the user row, both
 * tickets and the refresh token together, so both tickets stay redeemable (D16). The provider flag of the
 * ticket's provider is checked right after the ticket is read; a refusal rolls the consume back (D15).
 */
@Service
public class SocialRegistrationService {

    private final SocialSignupTicketService ticketService;
    private final SocialProviderGate gate;
    private final PhoneRegistrationService phoneRegistrationService;
    private final SocialIdentityLinker identityLinker;

    public SocialRegistrationService(SocialSignupTicketService ticketService, SocialProviderGate gate,
                                     PhoneRegistrationService phoneRegistrationService,
                                     SocialIdentityLinker identityLinker) {
        this.ticketService = ticketService;
        this.gate = gate;
        this.phoneRegistrationService = phoneRegistrationService;
        this.identityLinker = identityLinker;
    }

    /**
     * @throws SocialTicketInvalidException           400 {@code SOCIAL_TICKET_INVALID}
     * @throws com.beautica.common.exception.SocialAuthException 403 provider off; 409 {@code IDENTITY_IN_USE}
     * @throws com.beautica.common.exception.IdentityException   the registration-ticket errors, 409 phone taken
     */
    @Transactional
    public AuthResponse register(SocialRegisterRequest request) {
        SocialSignupTicket ticket = ticketService.consume(request.socialTicket(), SocialTicketPurpose.SIGNUP, null);
        gate.requireEnabled(ticket.getProvider());
        Role role = request.role().toRole();
        String businessName = businessNameFor(request, role);

        AuthResponse auth = phoneRegistrationService.register(new PhoneRegistrationService.PhoneAccount(
                request.registrationTicket(), null, role, request.firstName(), request.lastName(), businessName,
                request));
        identityLinker.linkNewUser(auth.userId(), ticket);
        return auth;
    }

    /** Same rule and same 400 as {@code AuthService#requireBusinessNameForOwner} for the password path. */
    private static String businessNameFor(SocialRegisterRequest request, Role role) {
        if (role != Role.SALON_OWNER) {
            return null;
        }
        if (request.businessName() == null || request.businessName().isBlank()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "businessName is required for SALON_OWNER");
        }
        return request.businessName();
    }
}
