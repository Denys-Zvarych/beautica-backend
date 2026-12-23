package com.beautica.auth.registration;

import com.beautica.auth.phoneotp.PhoneOtpPurpose;
import com.beautica.auth.phoneotp.PhoneOtpService;
import com.beautica.common.exception.IdentityException;
import com.beautica.common.exception.VerificationException;
import com.beautica.common.util.UaMobilePhone;
import com.beautica.auth.social.SocialTicketInvalidException;
import com.beautica.auth.social.SocialTicketPromoter;
import com.beautica.user.User;
import com.beautica.user.UserRepository;

import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * B514 (AUTH-41, AUTH-D11) — the phone step of registration: send an SMS code to a Ukrainian mobile number, then
 * trade a matching code for a single-use {@link RegistrationTicket}. REUSE-FIRST: the code lifecycle, SMS sender,
 * per-phone cap and 503 compensation are {@link PhoneOtpService}'s, with {@link PhoneOtpPurpose#REGISTRATION}.
 *
 * <p>Anti-enumeration (D3): send never looks at the users table — a taken phone gets the same 200 and the same SMS;
 * only verify, after the code proved the caller owns the phone, answers {@code 409 PHONE_ALREADY_REGISTERED}.
 */
@Service
public class RegistrationPhoneService {

    private static final Logger log = LoggerFactory.getLogger(RegistrationPhoneService.class);

    private final PhoneOtpService phoneOtpService;
    private final RegistrationTicketService ticketService;
    private final UserRepository userRepository;
    private final SocialTicketPromoter socialTicketPromoter;

    private final TransactionTemplate tx;

    public RegistrationPhoneService(PhoneOtpService phoneOtpService,
                                    RegistrationTicketService ticketService,
                                    UserRepository userRepository,
                                    SocialTicketPromoter socialTicketPromoter,
                                    PlatformTransactionManager txManager) {
        this.tx = new TransactionTemplate(txManager);
        this.phoneOtpService = phoneOtpService;
        this.ticketService = ticketService;
        this.userRepository = userRepository;
        this.socialTicketPromoter = socialTicketPromoter;
    }

    /**
     * Validates the number (AUTH-D15, no SMS for anything but a UA mobile) and sends the code. {@code NOT_SUPPORTED}:
     * the provider call must not hold a DB connection (see {@link PhoneOtpService#sendCode}).
     *
     * @throws IdentityException {@code 400 PHONE_NOT_UA_MOBILE}
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void sendCode(String rawPhone, String smsFormat) {
        String phone = UaMobilePhone.require(rawPhone);
        phoneOtpService.sendCode(phone, smsFormat, PhoneOtpPurpose.REGISTRATION);
    }

    /**
     * Redeems the code and mints the ticket in one transaction.
     *
     * @return the raw registration ticket
     * @throws VerificationException {@code 400 INVALID_CODE} for a wrong, expired, missing or other-purpose code
     * @throws IdentityException     {@code 409 PHONE_ALREADY_REGISTERED} when a verified account holds the phone
     *                               (the code is not burnt: the transaction rolls back)
     */
    @Transactional
    public String verifyCode(String rawPhone, String code) {
        return verifyCode(rawPhone, code, null);
    }

    /**
     * As above, and when the phone is already registered AND a social ticket was sent, the 409 carries the owner's id
     * for {@link #verifyAndPromote}. Nothing is written for the ticket here.
     */
    @Transactional
    public String verifyCode(String rawPhone, String code, String socialTicket) {
        String phone = UaMobilePhone.require(rawPhone);
        if (!phoneOtpService.consumeCode(phone, code, PhoneOtpPurpose.REGISTRATION)) {
            throw new VerificationException(VerificationException.Code.INVALID_CODE);
        }
        if (userRepository.existsByVerifiedPhone(phone)) {
            throw new PhoneAlreadyRegisteredException(phoneOwnerId(socialTicket, phone));
        }
        return ticketService.issue(phone);
    }

    /**
     * B672 (D4b, AUTH-121 / AUTH-E08), B687 (D5): {@link #verifyCode} in its own transaction; on the 409 that
     * transaction has ROLLED BACK (the SMS code is not used up and its connection is back in the pool) and only then is
     * a live {@code SIGNUP} social ticket promoted to {@code ACCOUNT_EXISTS} bound to the phone's owner — the SMS code
     * just proved the caller owns the phone. The same 409 is rethrown whatever the promotion does. At most one pool
     * connection per request at any time.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public String verifyAndPromote(String rawPhone, String code, String socialTicket) {
        try {
            return tx.execute(status -> verifyCode(rawPhone, code, socialTicket));
        } catch (PhoneAlreadyRegisteredException e) {
            promoteSocialTicket(socialTicket, e.matchedUserId());
            throw e;
        }
    }

    private UUID phoneOwnerId(String socialTicket, String phone) {
        if (socialTicket == null || socialTicket.isBlank()) {
            return null;
        }
        return userRepository.findByVerifiedPhone(phone).map(User::getId).orElse(null);
    }

    private void promoteSocialTicket(String socialTicket, UUID ownerId) {
        if (ownerId == null) {
            return;
        }
        try {
            socialTicketPromoter.promote(socialTicket, ownerId);
        } catch (SocialTicketInvalidException ignored) {
            // an unredeemable (or already promoted) ticket changes nothing: the caller still gets the plain 409
        } catch (RuntimeException e) {
            log.warn("social_ticket_promote_failed reason={}", e.getClass().getSimpleName());
        }
    }
}
