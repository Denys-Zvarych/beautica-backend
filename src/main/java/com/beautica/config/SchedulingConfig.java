package com.beautica.config;

import com.beautica.common.TransientDbFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.ErrorHandler;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

@Configuration
@EnableScheduling
public class SchedulingConfig {

    private static final Logger log = LoggerFactory.getLogger(SchedulingConfig.class);

    /**
     * Shared pool size for every {@code @Scheduled} task in this codebase (9 as of phase 335:
     * {@code NotificationOutboxDrainWorker}'s 5-second drain + reclaim pair, five daily
     * {@code *CleanupJob} sweeps including the phase-335 {@code InAppNotificationCleanupJob}
     * retention sweep, {@code BookingReminderJob}, {@code ClosureReminderJob}). Note: {@code
     * BookingReminderJob} runs {@code @Scheduled(cron = "0 0 * * * *")} — no {@code zone}, so the
     * default (UTC on Railway) — every hour on the hour, which means its {@code 03:00} tick also
     * lands inside the {@code 03:00-03:57} cleanup cluster described on {@code
     * InAppNotificationCleanupJob}'s own javadoc (alongside the outbox purge/verification/
     * password-reset/refresh-token jobs); that job's own duration is bounded by its 23-25h lookahead
     * window rather than an unbounded backlog, so it has not needed the same deliberate-slot
     * treatment those cleanup jobs got, but it is one more occupant of that window worth knowing
     * about if this pool is ever resized down. Raised from 2 to 4
     * (audit-fix cycle 1, finding 1) — at 2, the 5-second outbox drain could be starved for its
     * entire cadence by the retention sweep's own {@code maxBatchesPerRun}-bounded loop (up to 50
     * sequential {@code REQUIRES_NEW} batches) holding the other thread. Not yet
     * {@code @ConfigurationProperties}-driven: no other knob on this bean is either, and a plain
     * constant is simpler than adding a one-field config class for a single ops-tunable number that
     * has never needed tuning in this codebase. There are now 38 {@code @Scheduled} annotations in {@code src/main/java}
     * (grep {@code ^\s*@Scheduled}), including {@code PrivateBlobPurgeRetryJob} (5-minute fixed delay, R2 call outside
     * any transaction), {@code DbLatencyMonitor} (phase 667, 60 s fixed delay, short write probe) and
     * {@code OutboxBacklogMonitor} (phase 668, 60 s fixed delay, one read-only query, 5 s timeout) and
     * {@code SmsClubBalanceMonitor} (phase 669, daily 09:00 Europe/Kyiv cron, one short HTTP read, smsclub mode only);
     * and {@code SecondEdgePurgeJob} (phase 771, 10 s fixed delay, in-memory look only; the Cloudflare calls run on
     * {@code blobPurgeExecutor}); and {@code AppCheckProofs} (phase 793, every minute while App Check is not OFF: at
     * most one read and one claim statement, a granted claim adds three reads, an unconfirmed proof one read and one
     * write; it replaced the hourly {@code AppCheckLogOnlyAlarm}); pool size unchanged. Phase 795 adds three: {@code DailyNumbersJob#tick} twice (every 15 min from 08:30
     * to 11:45 Kyiv, at most one mail a day, sent in this thread: one Brevo call, far below the shutdown grace) and
     * {@code DailyMailState#refresh} (60 s fixed delay, one primary-key read); and {@code SwitchedOffAlarm} (phase 791,
     * prod only, a minute after start then daily, five in-memory checks); and {@code TelegramWebhookMonitor} (phase 789, 15 min
     * fixed delay, one short HTTP read, returns at once unless Telegram is on and live), 38 in all.
     */
    private static final int SCHEDULER_POOL_SIZE = 4;

    /**
     * Counted in the {@code RAILWAY_DEPLOYMENT_DRAINING_SECONDS} budget (Phase 367 D3, enforced by {@code RailwayConfigTest}).
     * 30 s (Phase 374): must exceed one in-flight outbox entry on the prod transport — Brevo API email (connect 3 s +
     * read 10 s) + push (connect 5 s + read 10 s) ≈ 28 s. A shorter grace cuts that entry mid-dispatch; it is then
     * reclaimed and re-sent on the next boot (a possible duplicate e-mail).
     */
    static final int SCHEDULER_SHUTDOWN_GRACE_SECONDS = 30;

    @Bean
    public TaskScheduler taskScheduler(Clock clock) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(SCHEDULER_POOL_SIZE);
        scheduler.setThreadNamePrefix("sched-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(SCHEDULER_SHUTDOWN_GRACE_SECONDS);
        scheduler.setErrorHandler(new ScheduledTaskErrorHandler(clock));
        return scheduler;
    }

    /**
     * Logs failures of scheduled tasks. The throwable is passed AS the throwable, never its message as a parameter
     * (a message parameter bypasses the Sentry scrubber's persistence branch; as a throwable the exception value is
     * replaced by the class name).
     *
     * <p>DB connection failures log one WARN line while the current streak is at most {@link #TRANSIENT_WARN_WINDOW}
     * old, then ERROR with the throwable so a persistent outage or pool starvation reaches Sentry. A streak ends when
     * no connection failure was seen for longer than the window.
     */
    static final class ScheduledTaskErrorHandler implements ErrorHandler {

        static final Duration TRANSIENT_WARN_WINDOW = Duration.ofMinutes(5);

        private final Clock clock;
        private Instant firstSeen;
        private Instant lastSeen;

        ScheduledTaskErrorHandler(Clock clock) {
            this.clock = clock;
        }

        @Override
        public void handleError(Throwable t) {
            if (TransientDbFailures.isDbConnectionFailure(t) && withinWarnWindow()) {
                Throwable root = TransientDbFailures.rootCause(t);
                log.warn("Scheduled task skipped, DB connection failure [{}] root={}", t.getClass().getSimpleName(),
                        root.getClass().getSimpleName());
                return;
            }
            log.error("Scheduled task error [{}]", t.getClass().getSimpleName(), t);
        }

        /** Records a connection failure and reports whether its streak is still inside the WARN window. */
        private synchronized boolean withinWarnWindow() {
            Instant now = clock.instant();
            if (lastSeen == null || Duration.between(lastSeen, now).compareTo(TRANSIENT_WARN_WINDOW) > 0) {
                firstSeen = now;
            }
            lastSeen = now;
            return Duration.between(firstSeen, now).compareTo(TRANSIENT_WARN_WINDOW) <= 0;
        }
    }
}
