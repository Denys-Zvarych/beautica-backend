package com.beautica.media.service;

import com.beautica.media.repository.PrivateBlobPurgeRepository;
import com.beautica.media.repository.PrivateBlobPurgeRepository.Claimed;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Phase 627 (MED-71, SUP-77) — durable retry queue for private-bucket deletes. {@link #enqueue} joins the transaction
 * that dereferences the key (MANDATORY: rollback means no row and no purge); the rest are short transactions of their
 * own, so no DB connection is held across an R2 call.
 */
@Service
@RequiredArgsConstructor
public class PrivateBlobPurgeQueue {

    static final Duration BACKOFF_BASE = Duration.ofMinutes(5);
    static final Duration BACKOFF_CAP = Duration.ofHours(6);
    private static final int MAX_SHIFT = 16;

    private final PrivateBlobPurgeRepository repository;

    /** {@code min(5 min x 2^(n-1), 6 h)}; attempts below 1 count as 1. */
    public static Duration backoff(int attempts) {
        int shift = Math.min(Math.max(attempts, 1) - 1, MAX_SHIFT);
        Duration delay = BACKOFF_BASE.multipliedBy(1L << shift);
        return delay.compareTo(BACKOFF_CAP) > 0 ? BACKOFF_CAP : delay;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(Collection<String> keys) {
        repository.enqueue(keys);
    }

    /** Enqueues in its own transaction, for callers with no (or an already-failed) transaction, e.g. failed-add discards. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void enqueueStandalone(Collection<String> keys) {
        repository.enqueue(keys);
    }

    /** Fast-path success: drops the rows of {@code deleted} keys. Own transaction (runs on the purge executor thread). */
    @Transactional(propagation = Propagation.REQUIRED)
    public void complete(Collection<String> deleted) {
        repository.deleteKeys(deleted);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public List<Claimed> claimDue(int limit) {
        return repository.claimDue(limit);
    }

    /** Deletes the confirmed rows and backs the failed ones off by their attempt count. */
    @Transactional(propagation = Propagation.REQUIRED)
    public void finish(Collection<Claimed> succeeded, Collection<Claimed> failed, String lastError) {
        repository.deleteKeys(succeeded.stream().map(Claimed::key).toList());
        repository.reschedule(failed, lastError, PrivateBlobPurgeQueue::backoff);
    }

    @Transactional(readOnly = true)
    public Optional<Instant> oldestEnqueuedAt() {
        return repository.oldestEnqueuedAt();
    }

    /** {@code keys} minus {@code failed}. */
    public static Set<String> keysMinus(Collection<String> keys, Collection<String> failed) {
        Set<String> result = new HashSet<>(keys);
        result.removeAll(failed);
        return result;
    }
}
