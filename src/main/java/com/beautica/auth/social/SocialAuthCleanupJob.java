package com.beautica.auth.social;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

/**
 * B671 — hourly hard-delete of expired social tickets and replay-guard rows. Same shape as
 * {@code RegistrationTicketCleanupJob}: bounded {@code DELETE}s, cutoff from the injected {@link Clock}; an expired
 * row can never be redeemed, so deletion is lossless. An expired ticket holding an Apple refresh token is handed to
 * the {@link ExpiredAppleTokenRevocationHook} first (R-BS15, B674: queued for revocation in this transaction).
 */
@Component
public class SocialAuthCleanupJob {

    static final int BATCH_SIZE = 500;
    private static final Logger log = LoggerFactory.getLogger(SocialAuthCleanupJob.class);

    private final SocialSignupTicketRepository ticketRepository;
    private final AuthReplayGuardRepository replayGuardRepository;
    private final ExpiredAppleTokenRevocationHook revocationHook;
    private final Clock clock;

    public SocialAuthCleanupJob(SocialSignupTicketRepository ticketRepository,
                                AuthReplayGuardRepository replayGuardRepository,
                                ExpiredAppleTokenRevocationHook revocationHook, Clock clock) {
        this.ticketRepository = ticketRepository;
        this.replayGuardRepository = replayGuardRepository;
        this.revocationHook = revocationHook;
        this.clock = clock;
    }

    /** Hourly at :17 UTC. */
    @Scheduled(cron = "${app.auth.social.cleanup-cron:0 17 * * * *}", zone = "UTC")
    @Transactional
    public void sweepExpired() {
        int[] deleted = sweep();
        if (deleted[0] > 0 || deleted[1] > 0) {
            log.info("Social auth cleanup: deleted {} expired ticket(s), {} expired replay-guard row(s)",
                    deleted[0], deleted[1]);
        }
    }

    /** Pages through the expired tickets that still hold an Apple token, {@value #BATCH_SIZE} per hook call. */
    private void handExpiredAppleTokensToRevocation(Instant cutoff) {
        Pageable page = PageRequest.of(0, BATCH_SIZE);
        Slice<SocialSignupTicketRepository.AppleTokenRow> slice;
        do {
            slice = ticketRepository.findExpiredWithAppleToken(cutoff, page);
            if (slice.hasContent()) {
                revocationHook.enqueue(slice.getContent().stream()
                        .map(row -> new ExpiredAppleTokenRevocationHook.ExpiredToken(row.getSubject(), row.getToken(),
                                row.getClientId()))
                        .toList());
            }
            page = slice.nextPageable();
        } while (slice.hasNext());
    }

    /** Package-private seam for tests. @return {tickets deleted, replay rows deleted} */
    @Transactional
    int[] sweep() {
        Instant cutoff = clock.instant();
        handExpiredAppleTokensToRevocation(cutoff);
        return new int[]{ticketRepository.deleteByExpiresAtBefore(cutoff),
                replayGuardRepository.deleteExpiredBefore(cutoff)};
    }
}
