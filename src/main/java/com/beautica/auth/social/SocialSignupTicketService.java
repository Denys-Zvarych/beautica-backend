package com.beautica.auth.social;

import com.beautica.auth.TokenGenerator;
import com.beautica.config.SocialAuthProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * B671 (D8) — mints and redeems {@link SocialSignupTicket}s; the social twin of {@code RegistrationTicketService}.
 *
 * <p>Every redeem failure — unknown, malformed, used, expired, burned, wrong purpose, wrong provider — is one
 * {@link SocialTicketInvalidException}, so the endpoint is no oracle for which tickets exist (AUTH-14 shape).
 * Redeeming runs under {@code SELECT … FOR UPDATE}: exactly one of N concurrent callers wins.
 */
@Service
public class SocialSignupTicketService {

    private final SocialSignupTicketRepository ticketRepository;
    private final TokenGenerator tokenGenerator;
    private final SocialAuthProperties properties;
    private final Clock clock;

    public SocialSignupTicketService(SocialSignupTicketRepository ticketRepository, TokenGenerator tokenGenerator,
                                     SocialAuthProperties properties, Clock clock) {
        this.ticketRepository = ticketRepository;
        this.tokenGenerator = tokenGenerator;
        this.properties = properties;
        this.clock = clock;
    }

    /** @return the RAW ticket — handed to the client exactly once, never persisted or logged */
    @Transactional
    public String issueSignup(SocialTicketIdentity identity) {
        String raw = tokenGenerator.generateToken();
        Instant now = clock.instant();
        ticketRepository.save(SocialSignupTicket.signup(tokenGenerator.hash(raw), identity, now,
                now.plus(properties.ticketTtl())));
        return raw;
    }

    /** @return the RAW ticket; redeemable only as link-login into {@code matchedUserId} */
    @Transactional
    public String issueAccountExists(SocialTicketIdentity identity, UUID matchedUserId) {
        String raw = tokenGenerator.generateToken();
        Instant now = clock.instant();
        ticketRepository.save(SocialSignupTicket.accountExists(tokenGenerator.hash(raw), identity, matchedUserId,
                now, now.plus(properties.ticketTtl())));
        return raw;
    }

    /**
     * Locks and validates a ticket without consuming it — for the steps that must read it first (promote, reserve a
     * link-login password attempt). {@code MANDATORY}: the row lock must live as long as the caller's transaction.
     *
     * @param expectedProvider null = any provider
     * @throws SocialTicketInvalidException for every unredeemable ticket
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public SocialSignupTicket lock(String rawTicket, SocialTicketPurpose expectedPurpose,
                                   SocialProvider expectedProvider) {
        if (rawTicket == null || rawTicket.isBlank()) {
            throw new SocialTicketInvalidException();
        }
        SocialSignupTicket ticket = ticketRepository.findByTokenHashForUpdate(tokenGenerator.hash(rawTicket))
                .orElseThrow(SocialTicketInvalidException::new);
        boolean usable = ticket.isRedeemableAt(clock.instant())
                && ticket.getPurpose() == expectedPurpose
                && (expectedProvider == null || ticket.getProvider() == expectedProvider);
        if (!usable) {
            throw new SocialTicketInvalidException();
        }
        return ticket;
    }

    /**
     * Redeems the ticket once and marks it used. {@code MANDATORY}: the used flag commits (or rolls back) together
     * with the account the caller creates or links.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public SocialSignupTicket consume(String rawTicket, SocialTicketPurpose expectedPurpose,
                                      SocialProvider expectedProvider) {
        SocialSignupTicket ticket = lock(rawTicket, expectedPurpose, expectedProvider);
        ticket.markConsumed(clock.instant());
        return ticket;
    }

    /** B672 D4b: a SIGNUP ticket whose phone matched an existing account becomes ACCOUNT_EXISTS for that user. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void promoteToAccountExists(SocialSignupTicket ticket, UUID userId) {
        ticket.promoteToAccountExists(userId);
    }

    /**
     * Link-login step 1: counts one password attempt BEFORE the (transaction-free) BCrypt check, so a parallel burst
     * cannot exceed the cap. {@code MANDATORY}, on a ticket obtained from {@link #lock}.
     *
     * @throws SocialTicketInvalidException when the cap is already reached
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reserveAttempt(SocialSignupTicket ticket) {
        if (!ticket.reserveAttempt(properties.ticketMaxFailedAttempts())) {
            throw new SocialTicketInvalidException();
        }
    }
}
