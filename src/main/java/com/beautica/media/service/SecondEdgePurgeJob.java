package com.beautica.media.service;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.AsyncConfig;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase 771 — clears a removed public photo from the edge cache a second time, so that a copy made at the moment of the
 * removal does not stay. The scheduler thread only takes what is due from {@link SecondPurgeQueue}; the Cloudflare
 * calls run on {@code blobPurgeExecutor}, one task at a time, so one of its two threads stays free for deletes.
 *
 * <p>Both hand-overs are a {@code BlobPurgeTask} with 0 keys: such a task in {@code blob_purges_lost_on_shutdown} is a
 * second clearing, and no file in R2 is orphaned by it.
 *
 * <p><b>Shutdown</b> (D6): one last task sends everything still waiting, each request once, none started more than
 * {@link #FLUSH_SEND_WINDOW} after the stop. The pool is a constructor parameter so that Spring destroys this bean,
 * and runs {@link #flushOnShutdown()}, before it closes the pool. Log lines carry counts only, never an address.
 */
@Slf4j
@Component
public class SecondEdgePurgeJob {

    static final int MAX_URLS_PER_LOOK = 1000;
    static final Duration FLUSH_SEND_WINDOW = Duration.ofSeconds(10);
    private static final long LOOK_SECONDS = 10;
    private static final String TRIES = "tries";

    private final CloudflareCachePurger purger;
    private final SecondPurgeQueue queue;
    private final TaskExecutor executor;
    private final Clock clock;
    private final AtomicBoolean taskRunning = new AtomicBoolean();
    private volatile Instant stoppedAt;

    public SecondEdgePurgeJob(CloudflareCachePurger purger,
                              @Qualifier("blobPurgeExecutor") TaskExecutor executor,
                              Clock clock) {
        this.purger = purger;
        this.queue = purger.secondPurges();
        this.executor = executor;
        this.clock = clock;
    }

    @Scheduled(initialDelay = LOOK_SECONDS, fixedDelay = LOOK_SECONDS, timeUnit = TimeUnit.SECONDS)
    public void run() {
        if (stopping() || !taskRunning.compareAndSet(false, true)) {
            return;
        }
        List<SecondPurgeQueue.Entry> batch = queue.takeDue(MAX_URLS_PER_LOOK);
        if (batch.isEmpty()) {
            taskRunning.set(false);
            return;
        }
        boolean handedOver = false;
        try {
            executor.execute(new AsyncConfig.BlobPurgeTask(() -> clearAgain(batch), 0));
            handedOver = true;
        } catch (RejectedExecutionException rejected) {
            // A full pool is expected; the finally block returns the batch.
        } finally {
            if (!handedOver) {
                logLost(queue.putBack(batch), "shutdown");
                taskRunning.set(false);
            }
        }
    }

    @PreDestroy
    void flushOnShutdown() {
        stoppedAt = clock.instant();
        int waiting = queue.size();
        if (waiting > 0) {
            log.info("event=cdn_second_purge_flush urls={}", waiting);
        }
        boolean handedOver = false;
        try {
            executor.execute(new AsyncConfig.BlobPurgeTask(this::flush, 0));
            handedOver = true;
        } catch (RejectedExecutionException rejected) {
            // The finally block logs what is lost.
        } finally {
            if (!handedOver) {
                logLost(queue.close().size(), "shutdown");
            }
        }
    }

    private boolean stopping() {
        return stoppedAt != null;
    }

    private void clearAgain(List<SecondPurgeQueue.Entry> batch) {
        List<String> urls = batch.stream().map(SecondPurgeQueue.Entry::url).toList();
        List<String> notConfirmed = urls;
        try {
            notConfirmed = purger.purgeAgain(urls, true, () -> !stopping());
        } catch (RuntimeException ex) {
            log.error("Second edge-cache clearing failed [{}]", ex.getClass().getSimpleName());
        } finally {
            settle(batch, notConfirmed);
            taskRunning.set(false);
        }
    }

    private void settle(List<SecondPurgeQueue.Entry> batch, List<String> notConfirmed) {
        SecondPurgeQueue.Settled settled = queue.settle(batch, new HashSet<>(notConfirmed));
        log.info("event=cdn_second_purge urls={} purged={} again={}",
                batch.size(), batch.size() - notConfirmed.size(), settled.again());
        logLost(settled.outOfTries(), TRIES);
        logLost(settled.lostClosed(), "shutdown");
    }

    private void flush() {
        List<String> rest = queue.close();
        if (rest.isEmpty()) {
            return;
        }
        Instant deadline = stoppedAt.plus(FLUSH_SEND_WINDOW);
        List<String> notConfirmed = rest;
        try {
            notConfirmed = purger.purgeAgain(rest, false, () -> clock.instant().isBefore(deadline));
        } catch (RuntimeException ex) {
            log.error("Second edge-cache clearing failed [{}]", ex.getClass().getSimpleName());
        } finally {
            log.info("event=cdn_second_purge_flushed urls={} purged={}",
                    rest.size(), rest.size() - notConfirmed.size());
            logLost(notConfirmed.size(), "shutdown");
        }
    }

    private static void logLost(int urls, String reason) {
        if (urls <= 0) {
            return;
        }
        if (TRIES.equals(reason)) {
            // Phase 791 D4: given up, so the removed photo may stay cached. "shutdown" is normal at each deploy.
            ExternalCallFailure.of("cloudflare", "purge").reason("second_purge_lost").detail("urls=" + urls).log(log);
        } else {
            log.warn("event=cdn_second_purge_lost urls={} reason={}", urls, reason);
        }
    }
}
