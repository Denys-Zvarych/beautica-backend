package com.beautica.auth;

import com.beautica.auth.dto.AuthResponse;
import com.beautica.auth.registration.RegistrationTicketService;
import com.beautica.booking.enums.AttachReason;
import com.beautica.client.service.ClientPhoneAttachService;
import com.beautica.common.exception.IdentityException;
import com.beautica.common.validation.TermsConsentPayload;
import com.beautica.master.service.MasterService;
import com.beautica.notification.telegram.account.TelegramGuestToAccountOffer;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

/**
 * B514 (AUTH-02, AUTH-D11) — creates a self-registered account from a registration ticket: the phone the ticket
 * proves becomes the account's verified phone, no email is stored, and the session starts at once.
 *
 * <p>Called by {@link AuthService#register} / {@link AuthService#registerIndependentMaster} inside their
 * transaction ({@code MANDATORY}): ticket consumption, the user row and (for an independent master) the master
 * profile commit or roll back together, so a failed registration leaves the ticket redeemable.
 */
@Service
public class PhoneRegistrationService {

    /** V244 partial unique index on verified phones. */
    static final String VERIFIED_PHONE_INDEX = "ux_users_verified_phone";

    private final RegistrationTicketService ticketService;
    private final UserRepository userRepository;
    private final MasterService masterService;
    private final AuthResponseBuilder authResponseBuilder;
    private final ClientPhoneAttachService clientPhoneAttachService;
    private final TelegramGuestToAccountOffer telegramOffer;
    private final Clock clock;

    public PhoneRegistrationService(RegistrationTicketService ticketService,
                                    UserRepository userRepository,
                                    MasterService masterService,
                                    AuthResponseBuilder authResponseBuilder,
                                    ClientPhoneAttachService clientPhoneAttachService,
                                    TelegramGuestToAccountOffer telegramOffer,
                                    Clock clock) {
        this.ticketService = ticketService;
        this.userRepository = userRepository;
        this.masterService = masterService;
        this.authResponseBuilder = authResponseBuilder;
        this.clientPhoneAttachService = clientPhoneAttachService;
        this.telegramOffer = telegramOffer;
        this.clock = clock;
    }

    /**
     * Self-registration fields of a phone account; {@code businessName} only for SALON_OWNER. Phone-first hardening
     * B12: carries the BCrypt hash, computed by the caller BEFORE its transaction — never the raw password.
     */
    public record PhoneAccount(String registrationTicket, String passwordHash, Role role, String firstName,
                               String lastName, String businessName, TermsConsentPayload consent) {

        /** Carries the ticket and the password hash — never print them. */
        @Override
        public String toString() {
            return "PhoneAccount[role=" + role + "]";
        }
    }

    /**
     * @throws IdentityException 400 {@code REGISTRATION_TICKET_INVALID}; 409 {@code PHONE_ALREADY_REGISTERED} when a
     *                           verified account took the phone after the ticket was issued
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public AuthResponse register(PhoneAccount account) {
        String phone = ticketService.consume(account.registrationTicket());
        assertPhoneFree(phone);
        Instant now = clock.instant();
        User user = User.registerWithVerifiedPhone(phone, account.passwordHash(),
                account.role(), account.firstName(), blankToNull(account.lastName()), account.businessName(), now);
        TermsConsentStamp.apply(user, account.consent(), now);
        User saved = saveClaimingPhone(userRepository, user);
        if (account.role() == Role.CLIENT) {
            // B527 (CLI-62): the guest / walk-in bookings made under this verified phone become the new account's own.
            clientPhoneAttachService.attachAfterCommit(saved, AttachReason.PHONE_VERIFIED);
            // Phase 772 (D25): a guest who connected Telegram is asked in the bot, after this commit.
            telegramOffer.askAfterCommit(saved.getId(), saved.getRole());
        }
        if (account.role() == Role.INDEPENDENT_MASTER) {
            masterService.createMasterForIndependentUser(saved.getId());
        }
        return authResponseBuilder.buildAuthResponse(saved);
    }

    /** AUTH-42 — fast path; the partial unique index is the race-proof backstop ({@link #saveClaimingPhone}). */
    void assertPhoneFree(String phoneE164) {
        if (userRepository.existsByVerifiedPhone(phoneE164)) {
            throw phoneTaken();
        }
    }

    /**
     * Flushes so a concurrent claim of the same phone hits {@code ux_users_verified_phone} here, as a clean
     * 409 {@code PHONE_ALREADY_REGISTERED}, instead of a 500 at commit. The transaction is rollback-only afterwards
     * either way. The ONE save path for every flow that persists a user with a verified phone (self-registration,
     * invite accept — {@link InviteService}; B516 add / change phone — {@code UserPhoneService}); never re-implement the index-name match.
     */
    public static User saveClaimingPhone(UserRepository userRepository, User user) {
        try {
            return userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException e) {
            String cause = String.valueOf(e.getMostSpecificCause().getMessage());
            if (cause.contains(VERIFIED_PHONE_INDEX)) {
                throw phoneTaken();
            }
            throw e;
        }
    }

    private static IdentityException phoneTaken() {
        return new IdentityException(IdentityException.Code.PHONE_ALREADY_REGISTERED);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
