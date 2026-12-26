package com.beautica.auth.social;

import com.beautica.auth.social.apple.AppleAuthClient;
import com.beautica.auth.social.apple.AppleCallException;
import com.beautica.auth.social.crypto.SocialTokenCipher;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.SocialAuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * B674 (D7, D9) — every 10 min: claim up to 10 due revocations, one at a time, ({@code FOR UPDATE SKIP LOCKED}), POST Apple's
 * {@code /auth/revoke} with the decrypted token, delete the row on 200.
 *
 * <p>Claim and result are separate short transactions so no row lock or connection is held across Apple's HTTP call.
 * The claim counts the attempt and pushes {@code next_attempt_at} out by the exponential backoff in the SAME
 * transaction, which is also the lease against a parallel instance (it no longer sees the row as due). After
 * {@value #MAX_ATTEMPTS} failed attempts an ERROR ({@code revoke_gave_up}) is logged and the row is deleted; an
 * unreadable token or {@code sub} (DV4) counts as a failed attempt and is kept until then. Just before each POST the job skips and deletes the row when the same Apple {@code sub} still has an identity or a
 * redeemable ticket (ruling M1: a revoke ends the whole authorization). Runs whenever Apple is configured ({@code team-id}), whatever the {@code enabled}
 * switch says; unconfigured it does nothing.
 */
@Component
public class ProviderRevocationJob {

    static final int BATCH_SIZE = 10;
    /** B687 (D7) — no new revoke starts after this long; the rest waits for the next run. */
    static final Duration RUN_BUDGET = Duration.ofSeconds(30);
    static final int MAX_ATTEMPTS = 10;
    static final Duration BACKOFF_BASE = Duration.ofMinutes(10);
    static final Duration BACKOFF_CAP = Duration.ofHours(12);
    private static final Logger log = LoggerFactory.getLogger(ProviderRevocationJob.class);

    private final PendingProviderRevocationRepository repository;
    private final UserIdentityRepository identityRepository;
    private final SocialSignupTicketRepository ticketRepository;
    private final AppleAuthClient client;
    private final SocialTokenCipher cipher;
    private final SocialAuthProperties properties;
    private final Clock clock;
    private final TransactionTemplate tx;

    public ProviderRevocationJob(PendingProviderRevocationRepository repository,
                                 UserIdentityRepository identityRepository,
                                 SocialSignupTicketRepository ticketRepository, AppleAuthClient client,
                                 SocialTokenCipher cipher, SocialAuthProperties properties, Clock clock,
                                 PlatformTransactionManager txManager) {
        this.repository = repository;
        this.identityRepository = identityRepository;
        this.ticketRepository = ticketRepository;
        this.client = client;
        this.cipher = cipher;
        this.properties = properties;
        this.clock = clock;
        this.tx = new TransactionTemplate(txManager);
    }

    /** Every 10 min. */
    @Scheduled(fixedDelayString = "${app.auth.social.revocation-interval:PT10M}",
            initialDelayString = "${app.auth.social.revocation-initial-delay:PT2M}")
    public void scheduledRun() {
        if (properties.apple().configured()) {
            runOnce();
        }
    }

    /**
     * One pass over the due rows, at most {@value #BATCH_SIZE} within {@link #RUN_BUDGET}; public for the ITs. Rows are
     * claimed one at a time, so a row the pass never reached keeps its attempt count and stays due.
     *
     * @return the number of rows claimed
     */
    public int runOnce() {
        Instant deadline = clock.instant().plus(RUN_BUDGET);
        int processed = 0;
        while (processed < BATCH_SIZE && clock.instant().isBefore(deadline)) {
            List<Claimed> claimed = tx.execute(status -> claim());
            if (claimed == null || claimed.isEmpty()) {
                break;
            }
            process(claimed.get(0));
            processed++;
        }
        return processed;
    }

    private record Claimed(java.util.UUID id, String clientId, byte[] tokenEnc, byte[] subjectEnc, int attempts) {
    }

    private List<Claimed> claim() {
        Instant now = clock.instant();
        return repository.claimDue(now, 1).stream().map(row -> {
            row.recordAttempt(now.plus(backoff(row.getAttempts() + 1)));
            return new Claimed(row.getId(), row.getClientId(), row.getTokenEnc(),
                    row.getSubjectEnc(), row.getAttempts());
        }).toList();
    }

    private void process(Claimed row) {
        String token;
        String subject;
        try {
            String aad = SocialTokenCipher.aad(SocialProvider.APPLE, row.clientId());
            token = cipher.open(row.tokenEnc(), aad);
            subject = cipher.open(row.subjectEnc(), aad + ProviderRevocationQueue.SUBJECT_AAD_SUFFIX);
        } catch (IllegalStateException e) {
            // DV4: the realistic cause is a rotation misconfiguration; keep the row so the key can be restored.
            ExternalCallFailure.of("apple", "revoke").reason("revoke_token_unreadable").log(log);
            onFailure(row, null);
            return;
        }
        if (grantInUse(subject)) {
            // Ruling M1: Apple's revoke ends the whole authorization, so a live grant is never revoked. No sub/token in the log.
            log.info("Apple revoke skipped: authorization in use");
            delete(row);
            return;
        }
        try {
            client.revoke(row.clientId(), token);
            delete(row);
        } catch (AppleCallException | IllegalStateException e) {
            onFailure(row, e instanceof AppleCallException a ? a : null);
        }
    }

    /** Ruling M1: an identity or a still-redeemable ticket holds the same {@code sub}. Short reads outside the claim tx. */
    private boolean grantInUse(String subject) {
        return identityRepository.existsByProviderAndSubject(SocialProvider.APPLE, subject)
                || ticketRepository.existsRedeemableBySubject(SocialProvider.APPLE, subject, clock.instant());
    }

    private void onFailure(Claimed row, AppleCallException failure) {
        if (row.attempts() >= MAX_ATTEMPTS) {
            ExternalCallFailure gaveUp = ExternalCallFailure.of("apple", "revoke").reason("revoke_gave_up");
            (failure != null && failure.http() != null ? gaveUp.http(failure.http()) : gaveUp).log(log);
            delete(row);
            return;
        }
        log.warn("Apple revoke attempt {} failed ({}), will retry", row.attempts(),
                failure == null ? "client_error" : failure.reason());
    }

    private void delete(Claimed row) {
        tx.executeWithoutResult(status -> repository.deleteById(row.id()));
    }

    /** Exponential: 10 min, 20, 40 … capped at 12 h. */
    static Duration backoff(int attempt) {
        long factor = 1L << Math.min(attempt - 1, 16);
        Duration delay = BACKOFF_BASE.multipliedBy(factor);
        return delay.compareTo(BACKOFF_CAP) > 0 ? BACKOFF_CAP : delay;
    }
}
