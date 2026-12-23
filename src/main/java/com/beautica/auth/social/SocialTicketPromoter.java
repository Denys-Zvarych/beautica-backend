package com.beautica.auth.social;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * B672 (D4b, AUTH-121 / AUTH-E08) — promotes a {@code SIGNUP} ticket to {@code ACCOUNT_EXISTS} bound to the owner of a
 * phone the registration step just proved by SMS code. Its own transaction, run AFTER the verify transaction has rolled
 * back (B687 D5): it never needs a second pool connection, and the SMS code stays unused.
 *
 * <p>A caller must catch {@link SocialTicketInvalidException} OUTSIDE this bean (an already promoted ticket raises it,
 * which makes a repeat a no-op). A ticket whose provider is switched off is ignored (D15: the OTP result is unchanged).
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
    @Transactional
    public boolean promote(String rawTicket, UUID phoneOwnerId) {
        SocialSignupTicket ticket = ticketService.lock(rawTicket, SocialTicketPurpose.SIGNUP, null);
        if (!gate.isEnabled(ticket.getProvider())) {
            return false;
        }
        ticketService.promoteToAccountExists(ticket, phoneOwnerId);
        return true;
    }
}
