package com.beautica.media.service;

import com.beautica.media.repository.PrivateBlobPurgeRepository.Claimed;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Phase 627 (MED-71, SUP-77) — retries private-bucket deletes the after-commit fast path did not confirm. Claims a
 * leased batch (short tx), calls R2 with no transaction open, then settles the batch (short tx). Never gives up; an
 * aggregated ERROR fires when a row's attempts reach a multiple of 10. Keys are never logged.
 */
@Slf4j
@Component
public class PrivateBlobPurgeRetryJob {

    static final int BATCH_SIZE = 100;
    static final int MAX_BATCHES_PER_TICK = 10;
    static final int STUCK_EVERY_ATTEMPTS = 10;
    static final String PARTIAL = "PARTIAL";
    static final String FAILED_KEYS_METRIC = "beautica.private_blob_purge.retry.failed.keys";

    private final PrivateBlobPurgeQueue queue;
    private final PrivateBlobStorage storage;
    private final Counter failedKeys;

    public PrivateBlobPurgeRetryJob(PrivateBlobPurgeQueue queue, PrivateBlobStorage storage,
                                    MeterRegistry meterRegistry) {
        this.queue = queue;
        this.storage = storage;
        this.failedKeys = Counter.builder(FAILED_KEYS_METRIC)
                .description("Private blob purge retry: keys the retry job could not delete")
                .register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${app.private-blob-purge.retry.fixed-delay-ms:300000}",
            initialDelayString = "${app.private-blob-purge.retry.initial-delay-ms:60000}")
    public void run() {
        runOnce();
    }

    /** One tick; returns the number of keys deleted. */
    int runOnce() {
        if (!storage.isEnabled()) {
            log.debug("Private blob purge retry skipped: private storage disabled");
            return 0;
        }
        int deleted = 0;
        List<Claimed> stuck = new ArrayList<>();
        for (int i = 0; i < MAX_BATCHES_PER_TICK; i++) {
            List<Claimed> claimed = queue.claimDue(BATCH_SIZE);
            if (claimed.isEmpty()) {
                break;
            }
            int succeeded = settle(claimed, stuck);
            deleted += succeeded;
            if (succeeded == 0) {
                break; // fully failed batch: R2 is down; the batch is rescheduled, do not pin one of the 4 scheduler-pool threads
            }
        }
        if (!stuck.isEmpty()) {
            reportStuck(stuck);
        }
        return deleted;
    }

    private int settle(List<Claimed> claimed, List<Claimed> stuck) {
        List<String> keys = claimed.stream().map(Claimed::key).toList();
        Set<String> failedSet;
        String error = PARTIAL;
        try {
            failedSet = storage.deleteFiles(keys);
        } catch (RuntimeException ex) {
            failedSet = Set.copyOf(keys);
            error = ex.getClass().getSimpleName();
        }
        List<Claimed> succeeded = new ArrayList<>();
        List<Claimed> failed = new ArrayList<>();
        for (Claimed c : claimed) {
            (failedSet.contains(c.key()) ? failed : succeeded).add(c);
        }
        queue.finish(succeeded, failed, error);
        if (!failed.isEmpty()) {
            failedKeys.increment(failed.size());
            failed.stream().filter(c -> c.attempts() % STUCK_EVERY_ATTEMPTS == 0).forEach(stuck::add);
        }
        return succeeded.size();
    }

    private void reportStuck(List<Claimed> stuck) {
        int minAttempts = stuck.stream().mapToInt(Claimed::attempts).min().orElse(STUCK_EVERY_ATTEMPTS);
        log.error("Private blob purge stuck (count={}, attempts>={}, oldestEnqueuedAt={})", stuck.size(), minAttempts,
                queue.oldestEnqueuedAt().orElse(null));
    }
}
