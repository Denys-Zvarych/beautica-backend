package com.beautica.notification.telegram.account;

import com.beautica.notification.telegram.link.TelegramLinkRetentionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.function.IntSupplier;

/**
 * Phase 772 (D12) — purges of account link data: expired tokens and links blocked for
 * {@link TelegramLinkRetentionService#BLOCKED_RETENTION_MONTHS} months (the guest rule). Deletion of an account is the
 * FK cascade; a phone change is {@code TelegramAccountLinkService#removeForUser}. Callers log counts only.
 */
@Service
@RequiredArgsConstructor
public class TelegramAccountRetentionService {

    private final TelegramAccountLinkRepository linkRepository;
    private final TelegramAccountLinkTokenRepository tokenRepository;

    /** @return tokens deleted */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int purgeExpiredTokens(Instant cutoff, int batchSize, int maxBatches) {
        return inBatches(() -> tokenRepository.deleteExpiredBatchBefore(cutoff, batchSize), batchSize, maxBatches);
    }

    /** @return links deleted */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int purgeBlockedLinks(Instant now, int batchSize, int maxBatches) {
        Instant cutoff = now.atOffset(ZoneOffset.UTC)
                .minusMonths(TelegramLinkRetentionService.BLOCKED_RETENTION_MONTHS).toInstant();
        return inBatches(() -> linkRepository.deleteBlockedBatchBefore(cutoff, batchSize), batchSize, maxBatches);
    }

    private static int inBatches(IntSupplier batch, int batchSize, int maxBatches) {
        int total = 0;
        for (int i = 0; i < maxBatches; i++) {
            int deleted = batch.getAsInt();
            total += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        return total;
    }
}
