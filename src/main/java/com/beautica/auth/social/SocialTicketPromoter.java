package com.beautica.auth.social;

import com.beautica.common.exception.SocialAuthException;
import com.beautica.user.User;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * B672 (D4b, AUTH-121 / AUTH-E08) — promotes a {@code SIGNUP} ticket to {@code ACCOUNT_EXISTS} bound to the owner of a
 * phone the registration step just proved by SMS code. Runs in its OWN transaction ({@code REQUIRES_NEW}): the
 * registration verify that calls it throws the unchanged 409 right afterwards, which rolls ITS transaction back (the
 * code is not burnt); the promotion must survive that.
 *
 * <p>A caller must catch {@link SocialTicketInvalidException} OUTSIDE this bean: thrown inside a transactional proxy
 * boundary it would mark that transaction rollback-only. A ticket whose provider is switched off is ignored (D15:
 * the OTP result is unchanged), as is any unredeemable ticket.
 */
@Component
public class SocialTicketPromoter {

    private final SocialSignupTicketService ticketService;
    private final SocialProviderGate gate;

    public SocialTicketPromoter(SocialSignupTicketService ticketService, SocialProviderGate gate) {
        this.ticketService = ticketService;
        this.gate = gate;
    }

    /**
     * @return {@code true} when the ticket was promoted; {@code false} when its provider is off
     * @throws SocialTicketInvalidException the ticket is not a live SIGNUP ticket (the caller ignores it)
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean promoteToOwnerOf(String rawTicket, User phoneOwner) {
        SocialSignupTicket ticket = ticketService.lock(rawTicket, SocialTicketPurpose.SIGNUP, null);
        if (!gate.isEnabled(ticket.getProvider())) {
            return false;
        }
        ticketService.promoteToAccountExists(ticket, phoneOwner.getId());
        return true;
    }
}
