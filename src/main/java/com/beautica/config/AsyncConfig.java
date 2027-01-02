package com.beautica.config;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import io.sentry.spring7.SentryTaskDecorator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.aop.interceptor.AsyncUncaughtExceptionHandler;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.core.task.TaskDecorator;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.task.DelegatingSecurityContextTaskExecutor;

/**
 * Async executors and their shutdown budget.
 *
 * <h4>Shutdown budget — sequential worst case ~205 s</h4>
 * <p>Each pool drains in its own {@code destroy()}, and Spring runs those calls SEQUENTIALLY, so the
 * worst case is the SUM of every {@code awaitTerminationSeconds} (an idle pool returns at once; the sum
 * is reached only when every pool is still busy). The ten pools in the table below, in table order:
 * 30+20+35+5+20+30+30+10+20+5 = 205 s. Adding the 30 s {@code SchedulingConfig} scheduler grace gives the
 * 235 s grace sum {@code RailwayConfigTest} computes from every {@code *_SHUTDOWN_GRACE_SECONDS} constant.
 *
 * <p><b>The deploy platform's SIGTERM→SIGKILL window must be at least this worst case.</b> A shorter
 * window kills the JVM mid-drain, losing the non-recoverable work below AND the abandonment report. On
 * Railway this is the service variable {@code RAILWAY_DEPLOYMENT_DRAINING_SECONDS} (&ge; this sum + the 30 s
 * scheduler grace ({@code SchedulingConfig}) + 2 lifecycle phases + margin = (205 + 30) + 2&times;20 + 20 = 295;
 * pinned by {@code RailwayConfigTest}). The push pool must drain before {@code FirebaseConfig} is destroyed
 * ({@code @DependsOn}, see {@code AsyncConfigShutdownOrderingTest}).
 *
 * <pre>
 * pool                       await  what is cut off, and is it recoverable?
 * pushTaskPool                 30 s  push nudges; at-most-once after hand-off, the in-app feed row is the
 *                                    source of truth. Outbox entry already SENT, so a cut push is not retried
 *                                    but nothing is lost from the feed. Drains BEFORE FirebaseConfig.destroy().
 * emailTaskPool                20 s  auth/password-reset OTP mails (user re-requests) and ops admin
 *                                    notifications (fire-and-forget). NOT outbox-backed -> cut = lost.
 * supportEmailTaskPool         35 s  Help/Contact mails. NOT outbox-backed -> cut = lost (user can resend).
 *                                    &ge; one in-flight Brevo API send WITH attachments (connect 3 s + the
 *                                    30 s send-with-attachments read budget, Phase 374) + margin.
 * reportEmailTaskPool           5 s  phase-395/414 "content reported" support e-mail. Since the phase-414
 *                                    audit-fix ONE task = 2 short DB transactions (content load, action-link
 *                                    mint) + one SMTP / Brevo send of up to ~25 s, so the 5 s grace can cut a
 *                                    task mid-send. Accepted: NOT outbox-backed -> cut = lost nudge; the
 *                                    content_reports row is the authoritative worklist, and tokens minted for
 *                                    an e-mail that never left are unreachable (only their hashes exist) and
 *                                    expire (7 d) and are purged by the retention job (expiry + 30 d).
 * smsSendExecutor              20 s  request-path booking SMS (walk-in / guest confirmation + guest
 *                                    cancellation) AND, since phase 390, guest provider-cancellation SMS
 *                                    handed off by the outbox drain, whose row is ALREADY SENT. NOT
 *                                    recoverable for either; reported at ERROR with counts. Phase 408: a
 *                                    guest / walk-in confirmation or provider-cancellation task is now a
 *                                    link lookup, then Telegram (gate wait <= 1 s + 2 s connect + 4 s
 *                                    read) then, on failure, SMS (3 s + 5 s) = 15 s, and on the 403 path
 *                                    also markBlocked (<= 3 s lock wait) = 18 s. Phase 772: before the
 *                                    Telegram send a message with a guest page link writes its mark, one
 *                                    more short transaction without a lock wait (NOWAIT), so still 18 s.
 *                                    The lookup and the mark can each also wait the full Hikari
 *                                    connection-timeout (10 s,
 *                                    pool exhausted): absolute worst case 38 s. The 20 s grace covers ONE
 *                                    in-flight task per worker on a healthy DB, not the pool-exhausted
 *                                    case (accepted: that task is cut and counted); a queue backlog is
 *                                    abandoned and counted, as before.
 * smsReminderDispatchExecutor  30 s  one hand-off task per hourly batch; cut = whole batch un-fanned-out.
 *                                    NOT recoverable (reminderSent already committed); reported at ERROR.
 * smsReminderExecutor          30 s  guest 24h / 2h (phase 413) reminders. NOT recoverable (reminderSent /
 *                                    reminder_2h_sent already committed); reported at ERROR. ~6 s drains a
 *                                    full queue at healthy RTT. Phase 408: a task is Telegram then SMS
 *                                    fallback (+ markBlocked on a 403), 18 s worst case (the phase-772 page
 *                                    mark waits on no lock), up to 38 s when the lookup and the mark both
 *                                    wait 10 s for a connection (accepted, see smsSendExecutor), so the 30 s
 *                                    grace covers ONE
 *                                    in-flight task per worker on a healthy DB; the rest is counted as
 *                                    lost.
 * cacheEvictionExecutor        10 s  in-memory Caffeine scans; the cache dies with the JVM -> irrelevant.
 * blobPurgeExecutor            20 s  after-commit R2 deletes of already-dereferenced blobs + the phase-417
 *                                    Cloudflare edge purge and the phase-771 second clearing (no new request
 *                                    10 s into shutdown); cut = accepted orphan blob / edge copy (never a
 *                                    dangling pointer), same policy as a failed delete; reported at WARN with
 *                                    task + key counts. 20 s covers one worst-case purge chunk (~15 s:
 *                                    2 s connect + 5 s read, 1 s pause, again).
 * watchStateExecutor            5 s  phase 786: one-statement writes of alarm counts (watch_state); cut = a
 *                                    few counts lost, the next refusal counts again.
 * total (sequential worst)    205 s  (10 pools; + 30 s SchedulingConfig = 235 s, see RailwayConfigTest)
 *
 * not in the sum (no drain)
 * telegramAccountExecutor    none    phase 772 account Telegram messages of the outbox drain; 1 thread, queue 50,
 *                                    AbortPolicy. Rows not handed over stay PENDING; the few handed over but not
 *                                    sent are lost in Telegram only, the feed row stays.
 * </pre>
 * Outbox-driven work (invite/booking email, push fan-out) is re-queued by the outbox drain worker on the
 * next boot unless the hand-off was already accepted (push: see
 * {@code PushNotificationService#sendToDevices}). Raising any value raises the required platform window.
 */
@Configuration
@EnableAsync
public class AsyncConfig implements AsyncConfigurer {

    private static final Logger log = LoggerFactory.getLogger(AsyncConfig.class);

    static final int EMAIL_SHUTDOWN_GRACE_SECONDS = 20;
    /** Phase 374: covers one attachment-bearing Brevo API send (connect 3 s + read 30 s) plus margin. */
    static final int SUPPORT_EMAIL_SHUTDOWN_GRACE_SECONDS = 35;
    /** Phase 395: one in-flight ids-only report nudge; the DB row is authoritative, so a cut send is accepted. */
    static final int REPORT_EMAIL_SHUTDOWN_GRACE_SECONDS = 5;
    static final int REPORT_EMAIL_QUEUE_CAPACITY = 50;
    static final int PUSH_SHUTDOWN_GRACE_SECONDS = 30;
    static final int SMS_SEND_SHUTDOWN_GRACE_SECONDS = 20;
    static final int CACHE_EVICTION_SHUTDOWN_GRACE_SECONDS = 10;
    /** Phase 417 audit-fix 2: one worst-case Cloudflare purge chunk (~15 s) plus margin. */
    static final int BLOB_PURGE_SHUTDOWN_GRACE_SECONDS = 20;
    static final int BLOB_PURGE_POOL_SIZE = 2;
    static final int BLOB_PURGE_QUEUE_CAPACITY = 500;

    /**
     * Shutdown grace of {@code smsReminderDispatchExecutor}: its task is a hand-off loop, not provider I/O.
     */
    static final int REMINDER_DISPATCH_SHUTDOWN_GRACE_SECONDS = 30;

    /**
     * Shutdown grace of the guest-reminder send pool, and the number reported in the abandonment log
     * line so the counts beside it are interpretable. Deliberately NOT raised to cover the worst-case
     * drain — see {@link #smsReminderExecutor()}.
     */
    static final int REMINDER_SHUTDOWN_GRACE_SECONDS = 30;

    /** Phase 786 — {@link #watchStateExecutor()} sizing and grace. */
    static final int WATCH_STATE_SHUTDOWN_GRACE_SECONDS = 5;
    static final int WATCH_STATE_QUEUE_CAPACITY = 200;

    /**
     * Webapp-classloader propagation shared by the three SecurityContext-wrapped pools: lets
     * ServiceLoader-based libs (jakarta.mail {@code StreamProvider}, FCM/APNs SDKs) resolve
     * {@code META-INF/services/} entries from the application classpath rather than the system loader.
     */
    private static TaskDecorator classLoaderPropagatingDecorator() {
        return runnable -> {
            ClassLoader cl = Thread.currentThread().getContextClassLoader();
            return () -> {
                ClassLoader prev = Thread.currentThread().getContextClassLoader();
                Thread.currentThread().setContextClassLoader(cl);
                try {
                    runnable.run();
                } finally {
                    Thread.currentThread().setContextClassLoader(prev);
                }
            };
        };
    }

    /**
     * Phase 371 (D5): copies the submitting thread's logging MDC (the {@code requestId}) onto the pool thread
     * for the task's duration, then restores the worker's previous MDC, so an async log line carries the
     * request ID of the request that queued it. Not applied to {@code blobPurgeExecutor}: its shutdown loss
     * report inspects the raw queued {@code BlobPurgeTask}s, which a decorator would wrap.
     */
    static TaskDecorator mdcPropagatingDecorator() {
        return runnable -> {
            Map<String, String> submitted = MDC.getCopyOfContextMap();
            return () -> {
                Map<String, String> previous = MDC.getCopyOfContextMap();
                setMdc(submitted);
                try {
                    runnable.run();
                } finally {
                    setMdc(previous);
                }
            };
        };
    }

    private static void setMdc(Map<String, String> context) {
        if (context == null) {
            MDC.clear();
        } else {
            MDC.setContextMap(context);
        }
    }

    /**
     * {@link #mdcPropagatingDecorator()} plus a per-task Sentry scope ({@link SentryTaskDecorator}, audit-fix
     * cycle 1, finding 4): the task runs in a scope forked from the submitter's at decoration time and the
     * previous scope is restored afterwards, so tags/breadcrumbs written by a pooled task never land in the
     * shared root scope or a later request. A no-op when Sentry is disabled. Applied innermost so the MDC
     * restore still runs last, including when {@code CallerRunsPolicy} runs the task on the caller thread.
     */
    static TaskDecorator taskContextDecorator() {
        TaskDecorator mdc = mdcPropagatingDecorator();
        TaskDecorator sentryScope = new SentryTaskDecorator();
        return runnable -> mdc.decorate(sentryScope.decorate(runnable));
    }

    /** {@link #classLoaderPropagatingDecorator()} plus {@link #taskContextDecorator()}. */
    private static TaskDecorator contextPropagatingDecorator() {
        TaskDecorator classLoader = classLoaderPropagatingDecorator();
        TaskDecorator taskContext = taskContextDecorator();
        return runnable -> taskContext.decorate(classLoader.decorate(runnable));
    }

    /**
     * Inner pool of {@link #emailExecutor(ThreadPoolTaskExecutor)}. Registered as its OWN bean so Spring
     * manages its lifecycle: with {@code waitForTasksToCompleteOnShutdown=true} a
     * {@link ThreadPoolTaskExecutor} bean drains its queue (within {@code awaitTerminationSeconds}) in its
     * {@code destroy()} during singleton destruction. Hidden inside a
     * {@link DelegatingSecurityContextTaskExecutor} it would never be shut down — in-flight sends would
     * race collaborators' destroy callbacks and DevTools restarts would leak threads and classloaders.
     * {@code defaultCandidate = false}: never autowired by type, only by explicit
     * {@code @Qualifier}; inject {@code emailExecutor}.
     */
    @Bean(name = "emailTaskPool", defaultCandidate = false)
    public ThreadPoolTaskExecutor emailTaskPool() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(5);
        executor.setQueueCapacity(150);
        executor.setThreadNamePrefix("email-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(EMAIL_SHUTDOWN_GRACE_SECONDS);
        executor.setTaskDecorator(contextPropagatingDecorator());
        executor.initialize();
        return executor;
    }

    // SMTP pool for invite and admin notification emails — FCM/APNs push gets a dedicated pool in Phase 5.8+.
    // Wrapped in DelegatingSecurityContextTaskExecutor so the calling thread's SecurityContext
    // (Authentication / actor identity) propagates into async tasks. Without this wrapper any
    // @Async method reading SecurityContextHolder.getContext().getAuthentication() observes null.
    // The wrapped pool is its own bean (emailTaskPool) so Spring owns its shutdown.
    @Bean(name = "emailExecutor")
    public TaskExecutor emailExecutor(@Qualifier("emailTaskPool") ThreadPoolTaskExecutor emailTaskPool) {
        return new DelegatingSecurityContextTaskExecutor(emailTaskPool);
    }

    /** Inner pool of {@link #supportEmailExecutor(ThreadPoolTaskExecutor)} — see {@link #emailTaskPool()}. */
    @Bean(name = "supportEmailTaskPool", defaultCandidate = false)
    public ThreadPoolTaskExecutor supportEmailTaskPool() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("support-email-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(SUPPORT_EMAIL_SHUTDOWN_GRACE_SECONDS);
        executor.setTaskDecorator(contextPropagatingDecorator());
        executor.initialize();
        return executor;
    }

    // Dedicated SMTP pool for Help/Contact-us support emails — isolated from emailExecutor
    // so a burst of ~5MB attachment sends cannot starve transactional auth/invite/password-reset
    // mail. Smaller pool (core 1, max 2, queue 20) because support traffic is low-volume and
    // already per-IP rate-limited (5/hr). Same SecurityContext + classloader propagation rationale
    // as emailExecutor (jakarta.mail StreamProvider ServiceLoader resolution).
    @Bean(name = "supportEmailExecutor")
    public TaskExecutor supportEmailExecutor(
            @Qualifier("supportEmailTaskPool") ThreadPoolTaskExecutor supportEmailTaskPool) {
        return new DelegatingSecurityContextTaskExecutor(supportEmailTaskPool);
    }

    /** Inner pool of {@link #reportEmailExecutor(ThreadPoolTaskExecutor)} — see {@link #emailTaskPool()}. */
    @Bean(name = "reportEmailTaskPool", defaultCandidate = false)
    public ThreadPoolTaskExecutor reportEmailTaskPool() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(REPORT_EMAIL_QUEUE_CAPACITY);
        executor.setThreadNamePrefix("report-email-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(REPORT_EMAIL_SHUTDOWN_GRACE_SECONDS);
        executor.setTaskDecorator(contextPropagatingDecorator());
        executor.initialize();
        return executor;
    }

    // Phase 395 — dedicated pool for "content reported" support nudges, isolated from supportEmailExecutor
    // so a report burst (20/user/day across many users) cannot queue ahead of, or reject, a user's
    // Help/Contact-us mail. Single thread, bounded queue, AbortPolicy: on saturation the listener logs
    // one WARN and drops the nudge — the content_reports row is the authoritative worklist. Same
    // SecurityContext + classloader propagation rationale as emailExecutor.
    //
    // Phase 414 audit-fix: the whole support e-mail (content load + action-link minting + send) runs on this pool
    // (ContentReportEmailDispatcher), not on the request thread. {@code @Profile("!test")}: the test profile registers
    // a synchronous stand-in under the SAME bean name ({@link #syncReportEmailExecutor()}).
    @Bean(name = "reportEmailExecutor")
    @Profile("!test")
    public TaskExecutor reportEmailExecutor(
            @Qualifier("reportEmailTaskPool") ThreadPoolTaskExecutor reportEmailTaskPool) {
        return new DelegatingSecurityContextTaskExecutor(reportEmailTaskPool);
    }

    /**
     * Test-profile counterpart of {@link #reportEmailExecutor(ThreadPoolTaskExecutor)} — inline execution, so an
     * integration test observes the support report e-mail (and its minted links) the moment {@code POST /reports}
     * returns (Anti-Bug §M: no sleeps, no races). Same bean name, mutually exclusive profile. The bounded production
     * pool and its AbortPolicy are pinned directly by {@code ContentReportEmailTest} via {@link #reportEmailTaskPool()}.
     */
    @Bean(name = "reportEmailExecutor")
    @Profile("test")
    public TaskExecutor syncReportEmailExecutor() {
        return new SyncTaskExecutor();
    }

    /**
     * Inner pool of {@link #pushExecutor(ThreadPoolTaskExecutor)} — see {@link #emailTaskPool()}.
     * {@code @DependsOn("firebaseConfig")} makes Spring destroy this pool (draining in-flight pushes via
     * {@code destroy()}) BEFORE {@code FirebaseConfig.destroy()} deletes the {@code FirebaseApp}; without
     * it the order would only be an accident of registration order.
     */
    @Bean(name = "pushTaskPool", defaultCandidate = false)
    @DependsOn("firebaseConfig")
    public ThreadPoolTaskExecutor pushTaskPool() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(20);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("push-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(PUSH_SHUTDOWN_GRACE_SECONDS);
        executor.setTaskDecorator(contextPropagatingDecorator());
        executor.initialize();
        return executor;
    }

    // FCM/APNs push — dedicated pool to prevent SMTP starvation under push burst.
    // Same SecurityContext propagation rationale as emailExecutor. pushTaskPool is drained in its
    // destroy() BEFORE firebaseConfig is destroyed, guaranteed by @DependsOn("firebaseConfig") on
    // pushTaskPool (dependents are destroyed first) — so queued pushes finish before FirebaseConfig.destroy().
    @Bean(name = "pushExecutor")
    public TaskExecutor pushExecutor(@Qualifier("pushTaskPool") ThreadPoolTaskExecutor pushTaskPool) {
        return new DelegatingSecurityContextTaskExecutor(pushTaskPool);
    }

    /**
     * Single-thread hand-off pool that carries the guest 24h reminder batch OFF the committing thread
     * before {@code GuestReminderDispatcher} fans it out across {@link #smsReminderExecutor()}.
     *
     * <p><b>Why this bean exists — measured, not assumed.</b> A
     * {@code @TransactionalEventListener(AFTER_COMMIT)} body runs on the thread that committed, and that
     * thread is <em>still holding its pooled Hikari connection</em>: Spring releases it at
     * {@code afterCompletion}/{@code doCleanupAfterCompletion}, one phase LATER. Instrumenting a real
     * commit against Testcontainers PostgreSQL, sampling {@code HikariPoolMXBean} and Hibernate's
     * {@code LogicalConnection} from inside the listener:
     *
     * <pre>
     * inside tx (post-query) : hikariActive=1  physicallyConnected=true   emBound=true
     * afterCommit ENTRY      : hikariActive=1  physicallyConnected=true   emBound=true
     * afterCommit EXIT (+4s) : hikariActive=1  physicallyConnected=true   emBound=true
     * after tx completion    : hikariActive=0  physicallyConnected=n/a    emBound=false
     * </pre>
     *
     * A 12 s listener body additionally tripped Hikari's own {@code leak-detection-threshold: 10000}
     * ("Apparent connection leak detected"). So <b>every millisecond spent in the listener is a
     * millisecond of pooled-connection hold</b>, against a production pool capped at 10.
     *
     * <p>That makes a BLOCKING submit loop in the listener a straight re-introduction of the very
     * backend-perf MEDIUM this whole change removed — it merely relocates "N × provider RTT while pinning
     * a connection" from inside the transaction to immediately after it. Measured with the real dispatcher
     * and the real pool, N=1000 at 50 ms/send: the listener held the connection for <b>3193 ms</b> (peak
     * {@code activeConnections}=1 throughout), matching the drain model
     * {@code (N − queue − pool) / poolSize × RTT}. Extrapolating that validated model to Turbosms's own
     * caps gives 6.2 s at a healthy 100 ms RTT and <b>~5 minutes</b> at the 5 s read-timeout cap — every
     * hour, on the hour.
     *
     * <p>So the listener now submits exactly ONE task here and returns. The N-wide fan-out runs on
     * {@code sms-reminder-dispatch-0}, a thread that holds no DB connection, serves no HTTP request and
     * blocks no scheduler slot — which is what makes {@link CallerBlocksPolicy} on the send pool
     * affordable. A separate pool rather than self-submission into {@code smsReminderExecutor}: a pool
     * whose own tasks block on its own queue can deadlock once every worker is a blocked coordinator.
     * Two pools with disjoint roles cannot form that cycle. (Anti-Bug §H-4 targets duplicate pools doing
     * the SAME work; these do different work, and the split is the deadlock-safety property.)
     *
     * <p>Queue 8 with {@code AbortPolicy}: the only publisher is an hourly cron, so one in-flight batch is
     * the norm and 8 absorbs eight consecutive sweeps whose fan-out overran the hour. A rejection here
     * drops a WHOLE batch, so the dispatcher logs it at ERROR rather than letting it pass as a count.
     *
     * <p>Shutdown truncation is reported by {@link ReminderLossReportingTaskExecutor}, independently of the
     * send pool: a task abandoned HERE is an entire un-fanned-out batch, which is why the report carries
     * the bean name.
     *
     * <p>{@code @Profile("!test")}: the test profile registers a synchronous stand-in under the SAME bean
     * name — see {@link #syncSmsReminderDispatchExecutor()} for why.
     */
    @Bean(name = "smsReminderDispatchExecutor")
    @Profile("!test")
    public TaskExecutor smsReminderDispatchExecutor() {
        ThreadPoolTaskExecutor executor =
                new ReminderLossReportingTaskExecutor("smsReminderDispatchExecutor", REMINDER_DISPATCH_SHUTDOWN_GRACE_SECONDS);
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setKeepAliveSeconds(60);
        executor.setQueueCapacity(8);
        executor.setThreadNamePrefix("sms-reminder-dispatch-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * Pool for the hourly guest 24h reminder SMS batch ({@code GuestReminderDispatcher}) — backend-perf
     * MEDIUM.
     *
     * <p>The reminder sweep used to make its N serial blocking Turbosms calls (3 s connect / 5 s read)
     * INSIDE its {@code @Transactional} method, holding a Hikari connection for the whole batch. The sends
     * now run here, strictly after that transaction commits, and concurrently rather than serially.
     *
     * <p><b>Sizing: {@code corePoolSize == maxPoolSize}, deliberately.</b> A {@link ThreadPoolExecutor}
     * only grows past its core size once the QUEUE IS FULL, so the earlier core=2 / max=8 / queue=500
     * shape delivered an effective concurrency of <b>2</b> for every batch under 501 — i.e. every real
     * batch — and the 8 threads it advertised existed only in the pathological case. Core and max are now
     * both 8, so all 8 workers are live from the first task; {@code allowCoreThreadTimeOut} lets them die
     * back after 60 s idle, so an hourly job does not hold 8 parked threads for the other 59 minutes.
     *
     * <p><b>{@code CallerBlocksPolicy}, NOT AbortPolicy — Anti-Bug §H-2 still honoured.</b> A rejected
     * reminder is a PERMANENTLY LOST one: {@code reminderSent = true} is already committed, so no later
     * sweep re-selects it. With AbortPolicy a batch of N &gt; queue + pool silently dropped its tail
     * (measured: N=1000 → 492 guests never reminded), and the booking endpoint that feeds this batch is
     * {@code permitAll} with a caller-chosen {@code startsAt} and no per-phone cap, so stacking one
     * hour-bucket is reachable. {@link CallerBlocksPolicy} instead back-pressures the submitter onto the
     * queue. This is not the {@code CallerRunsPolicy} that §H-2 bans: caller-runs would EXECUTE a blocking
     * Turbosms HTTP call on the caller, whereas this only parks it until a slot frees.
     *
     * <p><b>What makes that park affordable is {@link #smsReminderDispatchExecutor()}, not this bean.</b>
     * The submitter is NOT the committing thread — see the measurements on that bean, which show an
     * after-commit listener still pinning its Hikari connection. The submitter is
     * {@code sms-reminder-dispatch-0}, which holds nothing; parking it costs one idle thread and no
     * pooled resource. Do not move the fan-out back into the listener.
     *
     * <p><b>Shutdown drains for at most {@value #REMINDER_SHUTDOWN_GRACE_SECONDS} s, then abandons the
     * rest — and says so.</b> {@code reminderSent = true} is committed before dispatch, so a queued task
     * discarded at shutdown is a reminder that will never be retried.
     * {@code waitForTasksToCompleteOnShutdown} drains the queue rather than cancelling it, but
     * {@code awaitTerminationSeconds} caps how long that drain gets: a full queue of 500 sends at the
     * provider's 5 s read cap needs {@code 500 / 8 × 5 s ≈ 312 s}, so a 30 s grace completes only ~48 of
     * them and Spring then emits a bare "Timed out while waiting for executor to terminate" — up to ~450
     * already-flagged reminders vanishing per deploy with no count anywhere.
     *
     * <p><b>The grace is NOT raised to cover that worst case</b>, for three reasons. (1) 312 s exceeds the
     * platform's SIGTERM→SIGKILL window by a wide margin, so the JVM would be killed mid-wait and we would
     * lose both the reminders AND the report — a longer timeout buys nothing it can actually spend. (2) At
     * a healthy ~100 ms provider RTT the same full queue drains in ~6 s, so 30 s is already ~5× the
     * realistic requirement; the 5 s-per-send figure is a provider outage, in which case those sends are
     * failing rather than delivering. (3) The wait is paid on EVERY deploy, while the benefit exists only
     * in the pathological case. What was actually missing was observability, not patience — so
     * {@link ReminderLossReportingTaskExecutor} reports the abandoned counts at ERROR once the grace
     * expires.
     *
     * <p>No {@link DelegatingSecurityContextTaskExecutor} wrapper: the publisher is a
     * {@code @Scheduled} sweep with no {@code SecurityContext}, and the dispatcher reads none — it takes a
     * phone and a fully-rendered body, nothing principal-derived.
     *
     * <p>{@code @Profile("!test")}: the test profile registers a synchronous stand-in under the SAME bean
     * name — see {@link #syncSmsReminderExecutor()} for why.
     */
    @Bean(name = "smsReminderExecutor")
    @Profile("!test")
    public TaskExecutor smsReminderExecutor() {
        ThreadPoolTaskExecutor executor =
                new ReminderLossReportingTaskExecutor("smsReminderExecutor", REMINDER_SHUTDOWN_GRACE_SECONDS);
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(8);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setKeepAliveSeconds(60);
        executor.setQueueCapacity(500);
        executor.setThreadNamePrefix("sms-reminder-");
        executor.setRejectedExecutionHandler(new CallerBlocksPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * Pool for REQUEST-PATH outbound guest messages — the guest and walk-in booking confirmations
     * ({@code BookingSmsDispatcher}, backend-perf MEDIUM 2026-08-18). Since phase 408 each confirmation
     * goes through {@code GuestMessageRouter}: a link lookup (one short read transaction), then Telegram
     * when the phone has an ACTIVE link (gate wait &le; 1 s + 2 s connect + 4 s read = up to ~7 s) and, on
     * any Telegram failure, the SMS fallback (3 s connect + 5 s read = ~8 s), i.e. 15 s worst case per
     * task, 18 s with the post-403 {@code markBlocked} lock wait; the phase-772 page mark before the send takes its
     * rows with {@code NOWAIT} and adds no lock wait. The link lookup and the mark can each add up to
     * {@code spring.datasource.hikari.connection-timeout} (10 s) when the 10-connection pool is exhausted
     * — neither is separately bounded (see {@code GuestMessageRouter#deliver}): 38 s absolute worst case.
     *
     * <p><b>Why it is not {@link #smsReminderExecutor()}</b>, even though both send SMS (Anti-Bug
     * §H-4 asks for consolidation of pools doing the same work). The two differ in the only property
     * that decides a pool's configuration — <b>who submits, and what a rejection costs</b>:
     * <ul>
     *   <li>The reminder pool is fed by {@code sms-reminder-dispatch-0}, a thread holding no DB
     *       connection, no HTTP request and no scheduler slot, and a dropped reminder is
     *       unrecoverable ({@code reminderSent} is already committed). Hence
     *       {@link CallerBlocksPolicy}: park the submitter, never lose the task.</li>
     *   <li>This pool is fed from an {@code afterCommit} callback on the SERVLET thread, which still
     *       holds its pooled Hikari connection. Parking that thread is precisely the cost this pool
     *       exists to remove — {@link #smsReminderDispatchExecutor()}'s measurements are the reason
     *       — and a dropped walk-in confirmation is the mildest failure available (the booking is
     *       committed; the client made it in person). Hence {@code AbortPolicy} plus a structured
     *       drop log in the dispatcher.</li>
     * </ul>
     * Merging them would force one policy onto both and re-introduce one of the two defects. Two
     * pools, disjoint submitters, opposite rejection semantics — documented so the next consolidation
     * pass does not undo it.
     *
     * <p><b>Sizing.</b> {@code corePoolSize == maxPoolSize == 4} for the reason spelled out on
     * {@link #smsReminderExecutor()}: a {@link ThreadPoolExecutor} only grows past its core size once
     * the QUEUE is full, so a core smaller than max would deliver the core's concurrency and nothing
     * more. Four workers at a ~100 ms provider RTT (SMS or Telegram, plus a few ms of link lookup)
     * clear ~40 sends/s, orders of magnitude above the guest + walk-in create rate that the
     * {@code staffBookingSmsBuckets} / guest OTP budgets cap. {@code allowCoreThreadTimeOut} lets all
     * four die back after 60 s idle. The 200-slot queue IS the bulkhead against a provider outage:
     * unlinked phones (SMS only) at the 8 s SMS cap drain 4 / 8 = ~0.5 sends/s; linked phones during a
     * Telegram outage pay 15 s (Telegram ~7 s + SMS fallback ~8 s) = ~0.27 sends/s, ~0.22 at the 18 s
     * markBlocked path, and ~0.14 sends/s if the link lookup also waits its full 10 s for a Hikari
     * connection. A sustained outage therefore fills the queue and subsequent sends are
     * dropped-and-logged in bounded time instead of each paying a full timeout on a request thread.
     *
     * <p><b>Shared with the outbox drain (phase 390).</b> Guest provider-cancellation SMS are submitted
     * from the drain via {@code BookingSmsDispatcher#dispatchOrThrow}, which never takes the last
     * {@code BookingSmsDispatcher.OUTBOX_QUEUE_RESERVE} (50) slots — those stay free for the
     * request-path SMS above, which are dropped on rejection, while the outbox row is retried.
     *
     * <p>No {@link DelegatingSecurityContextTaskExecutor} wrapper: the task takes a phone and a
     * fully-rendered body, nothing principal-derived.
     *
     * <p>{@code @Profile("!test")}: the test profile registers a synchronous stand-in under the SAME
     * bean name — see {@link #syncSmsReminderDispatchExecutor()} for the general rationale, and note
     * that the wire-level suites ({@code WalkInBookingSmsIT} / {@code WalkInBookingSmsEnabledIT})
     * assert on recorded HTTP immediately after the create returns, so an async pool there would make
     * every one of those assertions a race.
     */
    @Bean(name = "smsSendExecutor")
    @Profile("!test")
    public TaskExecutor smsSendExecutor() {
        // Loss-reporting subclass (phase 390 perf LOW): the drain below can abandon queued SMS; without it
        // they vanish behind Spring's count-less timeout warning. Configuration is otherwise unchanged.
        ThreadPoolTaskExecutor executor = new SmsSendLossReportingTaskExecutor(SMS_SEND_SHUTDOWN_GRACE_SECONDS);
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setKeepAliveSeconds(60);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("sms-send-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setTaskDecorator(taskContextDecorator());
        // Drain on shutdown: a queued confirmation still has a real client waiting for it, and the
        // grace is short because the queue is small and the sends are independent.
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(SMS_SEND_SHUTDOWN_GRACE_SECONDS);
        executor.initialize();
        return executor;
    }

    /**
     * Test-profile counterpart of {@link #smsSendExecutor()} — inline execution, so a wire-level
     * integration test observes the Turbosms call deterministically the moment the create returns
     * (Anti-Bug §M — no {@code Thread.sleep}, no timing-dependent assertions). Same bean name and
     * mutually exclusive profile as the production bean, so the {@code @Qualifier} in
     * {@code BookingSmsDispatcher} resolves in every profile and can never fall back to Spring's
     * unbounded default executor.
     */
    @Bean(name = "smsSendExecutor")
    @Profile("test")
    public TaskExecutor syncSmsSendExecutor() {
        return new SyncTaskExecutor();
    }

    /**
     * Test-profile counterparts of {@link #smsReminderDispatchExecutor()} and
     * {@link #smsReminderExecutor()}: both stages of the guest-reminder hand-off run INLINE on the calling
     * thread, so an integration test that calls {@code BookingReminderJob#sendReminders()} observes the
     * resulting {@code SmsService} calls deterministically instead of racing two pool threads
     * (Anti-Bug §M — no {@code Thread.sleep}, no timing-dependent assertions).
     *
     * <h4>The regression these close</h4>
     * <p>Moving the sends off the committing thread turned every {@code verify(smsService, times(1))} that
     * follows a {@code sendReminders()} call in an integration test into a coin flip: the assertion runs on
     * the test thread the instant the sweep's transaction commits, while the sends are still queued on
     * {@code sms-reminder-dispatch-0} and then on {@code sms-reminder-*}. Two such assertions in
     * {@code GuestVisitLinkParityIT} went red in CI while a third, structurally identical one stayed green —
     * the signature of a race, not of a broken contract.
     *
     * <h4>Why bean-name + profile, and not {@code @Primary}</h4>
     * <p>{@code GuestReminderDispatcher} injects both pools by {@code @Qualifier}, and an explicit qualifier
     * outranks {@code @Primary} — a {@code @Primary} override in a {@code @TestConfiguration} would be
     * silently ignored and the tests would still race. These beans instead carry the SAME bean name as the
     * production ones with mutually exclusive profiles, so exactly one is ever registered and the qualifier
     * resolves to it in every profile. {@code ReminderExecutorProfileOverrideTest} pins that, per profile,
     * through a qualifier-injected probe.
     *
     * <h4>What is NOT weakened</h4>
     * <p>Production keeps the two-stage async hand-off unchanged: the O(1) after-commit body, the
     * single-thread dispatch pool, the 8-wide send pool, {@link CallerBlocksPolicy} and the shutdown loss
     * report. Those are pinned by {@code AsyncConfigTest}, which instantiates {@link AsyncConfig} directly
     * and therefore reads the production factory methods regardless of the active profile, and by
     * {@code GuestReminderDispatcherTest}, which drives the dispatcher against real pools.
     */
    @Bean(name = "smsReminderDispatchExecutor")
    @Profile("test")
    public TaskExecutor syncSmsReminderDispatchExecutor() {
        return new SyncTaskExecutor();
    }

    /** Test-profile counterpart of {@link #smsReminderExecutor()} — see {@link #syncSmsReminderDispatchExecutor()}. */
    @Bean(name = "smsReminderExecutor")
    @Profile("test")
    public TaskExecutor syncSmsReminderExecutor() {
        return new SyncTaskExecutor();
    }

    /**
     * {@link ThreadPoolTaskExecutor} that reports, at ERROR, what its shutdown grace period ABANDONED.
     *
     * <p><b>Why this exists.</b> Both reminder pools drain on shutdown, but only for
     * {@code awaitTerminationSeconds}; past that, Spring logs a bare "Timed out while waiting for executor
     * to terminate" carrying no count and no bean identity. For these two pools that silence is a data
     * loss: {@code reminderSent = true} is committed BEFORE dispatch, so nothing re-selects an abandoned
     * reminder on the next sweep. The line below is the only record that those guests exist.
     *
     * <p><b>Why a subclass and not {@code @PreDestroy} on {@code GuestReminderDispatcher}.</b> Spring
     * destroys dependents before their dependencies, and the dispatcher depends on both pools — so its
     * {@code @PreDestroy} runs while the pools are still fully alive and accepting work. It would report
     * the pre-shutdown backlog, which is not loss at all. Overriding {@link #shutdown()} is the only hook
     * that observes the queue at the moment it is genuinely abandoned.
     *
     * <p><b>The report is counts only</b> — no phone, no message body, nothing derived from a
     * {@code GuestReminderSms} (Anti-Bug §I). The queued tasks are opaque {@link Runnable}s here and are
     * never rendered.
     */
    static final class ReminderLossReportingTaskExecutor extends ThreadPoolTaskExecutor {

        /** Stable, machine-greppable alert token. Changing it silently disables downstream alerting. */
        static final String LOSS_EVENT = "event=sms_reminders_lost_on_shutdown";

        private final String beanName;
        private final int graceSeconds;

        ReminderLossReportingTaskExecutor(String beanName, int graceSeconds) {
            this.beanName = beanName;
            this.graceSeconds = graceSeconds;
            setWaitForTasksToCompleteOnShutdown(true);
            setAwaitTerminationSeconds(graceSeconds);
        }

        /**
         * {@code super.shutdown()} stops task acceptance and then blocks for up to {@code graceSeconds}.
         * Whatever is still queued or still running when it returns is abandoned — the JVM is on its way
         * out — so that is the instant worth reporting.
         */
        @Override
        public void shutdown() {
            super.shutdown();
            reportAbandonedWork();
        }

        /**
         * Emits the abandonment line, or nothing at all when the drain completed. Staying silent on a
         * clean shutdown is deliberate: an ERROR on every deploy would train the alert to be ignored.
         */
        void reportAbandonedWork() {
            int queuedTasksAbandoned;
            int inFlightTasksKilled;
            try {
                ThreadPoolExecutor pool = getThreadPoolExecutor();
                queuedTasksAbandoned = pool.getQueue().size();
                inFlightTasksKilled = pool.getActiveCount();
            } catch (IllegalStateException e) {
                return; // Never initialized — it cannot have been carrying work.
            }
            if (queuedTasksAbandoned == 0 && inFlightTasksKilled == 0) {
                return;
            }
            log.error("{} executor={} queuedTasksAbandoned={} inFlightTasksKilled={} graceSeconds={} — "
                            + "queued tasks are already committed as reminderSent and no later sweep "
                            + "re-selects them; in-flight tasks were cut mid-request, delivery unknown "
                            + "(phase 408: counts include routed reminders, Telegram attempt + SMS fallback)",
                    LOSS_EVENT, beanName, queuedTasksAbandoned, inFlightTasksKilled, graceSeconds);
        }
    }

    /**
     * {@link ThreadPoolTaskExecutor} for {@link #smsSendExecutor()} that reports, at ERROR, the booking SMS
     * its shutdown grace ABANDONED (phase 390, perf LOW) — the same {@link #shutdown()} hook, for the same
     * reason, as {@link ReminderLossReportingTaskExecutor}. Since phase 390 this pool also carries the
     * guest provider-cancellation SMS, whose outbox row is already {@code SENT} once the hand-off was
     * accepted, so an abandoned task is a message no one will ever retry. Silent on a clean drain.
     * Counts only — the queued tasks hold a phone and a rendered body and are never rendered (Anti-Bug §I).
     * Behaviour is otherwise identical to a plain {@link ThreadPoolTaskExecutor}.
     */
    static final class SmsSendLossReportingTaskExecutor extends ThreadPoolTaskExecutor {

        /** Stable, machine-greppable alert token. Changing it silently disables downstream alerting. */
        static final String LOSS_EVENT = "event=booking_sms_lost_on_shutdown";

        private final int graceSeconds;

        SmsSendLossReportingTaskExecutor(int graceSeconds) {
            this.graceSeconds = graceSeconds;
            setWaitForTasksToCompleteOnShutdown(true);
            setAwaitTerminationSeconds(graceSeconds);
        }

        @Override
        public void shutdown() {
            super.shutdown();
            reportAbandonedWork();
        }

        void reportAbandonedWork() {
            int queuedTasksAbandoned;
            int inFlightTasksKilled;
            try {
                ThreadPoolExecutor pool = getThreadPoolExecutor();
                queuedTasksAbandoned = pool.getQueue().size();
                inFlightTasksKilled = pool.getActiveCount();
            } catch (IllegalStateException e) {
                return; // Never initialized — it cannot have been carrying work.
            }
            if (queuedTasksAbandoned == 0 && inFlightTasksKilled == 0) {
                return;
            }
            log.error("{} executor=smsSendExecutor queuedTasksAbandoned={} inFlightTasksKilled={} graceSeconds={} "
                            + "— queued booking SMS will never be sent; in-flight sends were cut, delivery unknown "
                            + "(phase 408: counts include routed provider cancellations, Telegram + SMS fallback)",
                    LOSS_EVENT, queuedTasksAbandoned, inFlightTasksKilled, graceSeconds);
        }
    }

    /**
     * Rejection handler that BLOCKS the submitter until a queue slot frees instead of discarding the task.
     *
     * <p>Used only by {@link #smsReminderExecutor()}, where a discarded task is an unrecoverable loss (the
     * booking's {@code reminderSent} flag is already committed, so nothing re-queues it). Blocking is safe
     * there and only there, and only because the submitter is {@code sms-reminder-dispatch-0}: a thread
     * holding no pooled DB connection, no HTTP request and no scheduler slot. It is NOT safe on a thread
     * that has just committed — see {@link #smsReminderDispatchExecutor()} for the measurements.
     *
     * <p>Parks with a bounded {@code offer} rather than an unbounded {@code put} so the submitter
     * re-checks shutdown on every pass: {@code shutdownNow()} stops the workers, and a thread blocked in
     * {@code put()} on a queue nothing will ever drain would hang JVM shutdown outright. Interrupt
     * restores the flag before rethrowing, so cancellation is observable rather than swallowed.
     *
     * <p>The task cannot be stranded by worker starvation: {@code ThreadPoolExecutor.getTask()} refuses to
     * let the last worker exit while the queue is non-empty, even under
     * {@code allowCoreThreadTimeOut(true)}.
     */
    static final class CallerBlocksPolicy implements RejectedExecutionHandler {

        /** Re-check shutdown this often while parked; short enough that shutdown is never perceptibly delayed. */
        private static final long OFFER_POLL_MILLIS = 100L;

        @Override
        public void rejectedExecution(Runnable task, ThreadPoolExecutor executor) {
            try {
                while (!executor.isShutdown()) {
                    if (executor.getQueue().offer(task, OFFER_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                        return;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RejectedExecutionException("Interrupted while queueing task", e);
            }
            throw new RejectedExecutionException("smsReminderExecutor is shut down — task not queued");
        }
    }

    /**
     * Pool for master-availability cache eviction ({@code MasterCachePrefixEvictor}) — Perf MEDIUM-3.
     *
     * <p>Eviction is an O(cacheSize) Caffeine keyset scan across up to 5 caches (×M masters for a
     * service-definition mutation). It used to run synchronously on the committing request thread, adding
     * up to ~200 000 key comparisons to a booking-create / schedule-write response and — because
     * {@code removeIf} takes the same ConcurrentHashMap bin lock that {@code sync=true}'s
     * {@code computeIfAbsent} holds across its DB round-trips — occasionally stalling on a concurrent
     * reader's DB latency. Moving it here takes it off the critical path entirely; it still runs strictly
     * after commit (callers submit from {@code afterCommit}).
     *
     * <p><b>CallerRunsPolicy, deliberately.</b> The Anti-Bug §H-2 ban on caller-runs targets SMTP /
     * notification pools, where saturation re-introduces synchronous NETWORK I/O on the request thread.
     * The trade-off inverts here: the task is a pure in-memory scan, and {@code AbortPolicy} would DROP an
     * eviction, serving stale availability for the full 60-second cache TTL (a client offered a day that is
     * actually full — the exact bug the eviction exists to prevent). Caller-runs degrades, at worst, to the
     * pre-fix behaviour. The queue is sized generously so that fallback stays a pathological case.
     *
     * <p><b>corePoolSize = 2, not 1</b> (backend-perf LOW, 2026-08-13). {@code maxPoolSize = 2} alone
     * did NOT deliver two workers: {@link ThreadPoolExecutor} only grows past the core size once the
     * queue is FULL, so with a 1000-slot queue this pool was single-threaded in every state short of
     * a 1000-task backlog. That made it a single point of serialization for the exact stall the
     * paragraph above documents — one eviction blocked on a {@code sync = true} reader's DB
     * round-trip held up EVERY other master's eviction platform-wide, for ~50-200 ms. Raising the
     * core to 2 is safe rather than merely faster: {@code MasterCachePrefixEvictor} is stateless
     * (its only field is the {@code CacheManager}) and each task is an idempotent "remove every key
     * with this master's prefix", so concurrent tasks either touch disjoint key sets (different
     * masters) or perform the identical removal (same master) — there is no ordering guarantee to
     * lose. Nothing sequences read-side repopulation against this queue today either: a reader can
     * always {@code computeIfAbsent} between two queued evictions, single-threaded or not. The
     * rejection path is unchanged-or-better (max was already 2, so caller-runs fires no sooner), and
     * the cost is one lazily-created thread. Throughput was never the problem — measured load is
     * ~0.24 sweeps/sec against roughly 10 000/sec of capacity — head-of-line blocking was, and
     * headroom does not fix that.
     *
     * <p>No {@link DelegatingSecurityContextTaskExecutor} wrapper: eviction reads no
     * {@code SecurityContext} — it takes a masterId and cache names, nothing principal-derived.
     */
    @Bean(name = "cacheEvictionExecutor")
    @Profile("!test")
    public TaskExecutor cacheEvictionExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(1000);
        executor.setThreadNamePrefix("cache-evict-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setTaskDecorator(taskContextDecorator());
        // Drain the queue on shutdown: a dropped eviction outlives the JVM only as a stale entry in a
        // cache that dies with it, but an in-flight one must not be interrupted mid-scan.
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(CACHE_EVICTION_SHUTDOWN_GRACE_SECONDS);
        executor.initialize();
        return executor;
    }

    /**
     * Test-profile counterpart of {@link #cacheEvictionExecutor()}: eviction runs INLINE on the calling
     * thread, so an integration test that writes a booking/schedule and immediately re-reads availability
     * observes the eviction deterministically instead of racing a pool thread (Anti-Bug §M — no
     * {@code Thread.sleep}, no timing-dependent assertions). The production async path is exercised by
     * {@code MasterCachePrefixEvictorTest}, which drives the evictor directly.
     *
     * <p>Both beans carry the SAME bean name and mutually exclusive profiles, so exactly one is ever
     * registered — the {@code @Async("cacheEvictionExecutor")} qualifier resolves in every profile and can
     * never silently fall back to Spring's default {@code SimpleAsyncTaskExecutor} (which would spawn an
     * unbounded thread per eviction).
     */
    @Bean(name = "cacheEvictionExecutor")
    @Profile("test")
    public TaskExecutor syncCacheEvictionExecutor() {
        return new SyncTaskExecutor();
    }

    /**
     * Pool for after-commit R2 blob purges ({@code AfterCommitBlobPurger}) — backend-perf P-M2.
     *
     * <p>An {@code afterCommit} callback runs on the committing thread while it still holds its pooled
     * Hikari connection (measurements on {@link #smsReminderDispatchExecutor()}), so an inline R2
     * {@code DeleteObjects} round-trip (30 s socket cap) pinned one of the 10 production connections per
     * avatar replace / account delete / staff removal. The callback now submits ONE task here and returns.
     *
     * <p><b>Why not an existing pool.</b> {@code cacheEvictionExecutor} is {@code CallerRunsPolicy} by design
     * (in-memory work, a dropped eviction is a correctness bug) — under saturation it would run the R2
     * round-trip right back on the committing thread. {@code emailExecutor}/{@code pushExecutor} are SMTP /
     * FCM pools wrapped in a SecurityContext propagator; sharing them would let a slow R2 starve mail/push.
     *
     * <p><b>{@code AbortPolicy} + bounded queue.</b> A purge whose blob is already dereferenced in the DB is
     * the cheapest possible loss — an orphan blob, the same outcome as a failed delete — so a rejection is
     * dropped and logged by the submitter (key list omitted) instead of back-pressuring a request thread.
     * {@code core == max} for the reason given on {@link #smsReminderExecutor()} (a pool only grows past its
     * core once the queue is full); {@code allowCoreThreadTimeOut} lets both die back when idle.
     *
     * <p>No {@link DelegatingSecurityContextTaskExecutor}: the task takes a key list, nothing
     * principal-derived. {@code @Profile("!test")} — see {@link #syncBlobPurgeExecutor()}.
     */
    @Bean(name = "blobPurgeExecutor")
    @Profile("!test")
    public TaskExecutor blobPurgeExecutor() {
        // Loss-reporting subclass (perf PERF-2): the 20 s drain can abandon up to BLOB_PURGE_QUEUE_CAPACITY
        // queued purges; without it they vanish behind Spring's count-less timeout warning.
        ThreadPoolTaskExecutor executor = new BlobPurgeLossReportingTaskExecutor(BLOB_PURGE_SHUTDOWN_GRACE_SECONDS);
        executor.setCorePoolSize(BLOB_PURGE_POOL_SIZE);
        executor.setMaxPoolSize(BLOB_PURGE_POOL_SIZE);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setKeepAliveSeconds(60);
        executor.setQueueCapacity(BLOB_PURGE_QUEUE_CAPACITY);
        executor.setThreadNamePrefix("blob-purge-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * One {@code blobPurgeExecutor} task plus the number of R2 keys it would delete. {@code AfterCommitBlobPurger}
     * submits every purge wrapped in this, so {@link BlobPurgeLossReportingTaskExecutor} can report how many
     * KEYS a truncated shutdown orphaned, not just how many opaque tasks. Counts only — the body is never
     * rendered (its {@code toString} is not called; keys embed user/entity UUIDs).
     */
    public record BlobPurgeTask(Runnable body, int keyCount) implements Runnable {

        public BlobPurgeTask {
            Objects.requireNonNull(body, "body");
        }

        @Override
        public void run() {
            body.run();
        }
    }

    /**
     * {@link ThreadPoolTaskExecutor} for {@link #blobPurgeExecutor()} that reports, at WARN, the purges its
     * shutdown grace ABANDONED (perf PERF-2) — the same {@link #shutdown()} hook, for the same reason, as
     * {@link ReminderLossReportingTaskExecutor}: only after {@code super.shutdown()} returns is the queue
     * genuinely abandoned. WARN, not ERROR: an abandoned purge is an orphan blob (storage cost), never lost
     * user data. Silent on a clean drain. Counts only ({@link #LOSS_EVENT}, queued tasks, the orphaned key
     * total summed from {@link BlobPurgeTask#keyCount()}, in-flight tasks, grace).
     */
    static final class BlobPurgeLossReportingTaskExecutor extends ThreadPoolTaskExecutor {

        /** Stable, machine-greppable alert token. Changing it silently disables downstream alerting. */
        static final String LOSS_EVENT = "event=blob_purges_lost_on_shutdown";

        private final int graceSeconds;

        BlobPurgeLossReportingTaskExecutor(int graceSeconds) {
            this.graceSeconds = graceSeconds;
            setWaitForTasksToCompleteOnShutdown(true);
            setAwaitTerminationSeconds(graceSeconds);
        }

        @Override
        public void shutdown() {
            super.shutdown();
            reportAbandonedWork();
        }

        void reportAbandonedWork() {
            int queuedTasksAbandoned;
            long queuedKeysOrphaned = 0;
            int inFlightTasksKilled;
            try {
                ThreadPoolExecutor pool = getThreadPoolExecutor();
                Runnable[] queued = pool.getQueue().toArray(new Runnable[0]);
                queuedTasksAbandoned = queued.length;
                for (Runnable task : queued) {
                    if (task instanceof BlobPurgeTask purge) {
                        queuedKeysOrphaned += purge.keyCount();
                    }
                }
                inFlightTasksKilled = pool.getActiveCount();
            } catch (IllegalStateException e) {
                return; // Never initialized — it cannot have been carrying work.
            }
            if (queuedTasksAbandoned == 0 && inFlightTasksKilled == 0) {
                return;
            }
            log.warn("{} executor=blobPurgeExecutor queuedTasksAbandoned={} queuedKeysOrphaned={} "
                            + "inFlightTasksKilled={} graceSeconds={} — queued blobs are already dereferenced "
                            + "in the DB and are now orphaned in R2; in-flight deletes were cut, outcome unknown",
                    LOSS_EVENT, queuedTasksAbandoned, queuedKeysOrphaned, inFlightTasksKilled, graceSeconds);
        }
    }

    /**
     * Test-profile counterpart of {@link #blobPurgeExecutor()}: purges run INLINE, so an integration test
     * asserts on the mocked R2 the moment the request returns (Anti-Bug §M — no sleeps, no races). Same
     * bean name, mutually exclusive profile, so the {@code @Qualifier} in {@code AfterCommitBlobPurger}
     * resolves in every profile. The production pool is pinned by {@code AsyncConfigTest} and its
     * off-thread hand-off by {@code AfterCommitBlobPurgerTest}.
     */
    @Bean(name = "blobPurgeExecutor")
    @Profile("test")
    public TaskExecutor syncBlobPurgeExecutor() {
        return new SyncTaskExecutor();
    }

    /** Phase 400 audit cycle 1 — {@link #reviewInviteExecutor()} sizing. */
    static final int REVIEW_INVITE_POOL_SIZE = 2;
    static final int REVIEW_INVITE_QUEUE_CAPACITY = 200;

    /**
     * Pool for the after-commit review-invite insert ({@code ReviewInviteScheduler}, phase 400 audit cycle 1).
     *
     * <p>An {@code AFTER_COMMIT} listener runs on the committing thread while it still holds its pooled Hikari
     * connection, so the listener's {@code REQUIRES_NEW} insert pinned a SECOND connection per guest completion. The
     * listener now runs here: one short read + one insert per task.
     *
     * <p><b>{@code CallerRunsPolicy}, deliberately.</b> This is a DB insert, not SMTP/SMS I/O (§H-2 does not apply):
     * a dropped task is a guest who silently never gets a review invite, while caller-runs under saturation is just
     * the pre-audit inline behaviour. Bounded queue + {@code core == max} (see {@link #smsReminderExecutor()} for why
     * a smaller core never grows).
     *
     * <p><b>Shutdown.</b> {@code waitForTasksToCompleteOnShutdown} with NO {@code awaitTerminationSeconds}: the
     * queued tasks are millisecond inserts, drained inside the lifecycle stop phase that {@code RailwayConfigTest}
     * already budgets (2 &times; {@code timeout-per-shutdown-phase}), so no {@code *_SHUTDOWN_GRACE_SECONDS} is added
     * to the sequential sum. A task cut there loses that visit's invite — the same accepted outcome as the
     * listener's own failure path (logged and dropped); nothing else depends on the row.
     *
     * <p>No {@link DelegatingSecurityContextTaskExecutor}: the task reads ids from the event, nothing
     * principal-derived. {@code @Profile("!test")} — see {@link #syncReviewInviteExecutor()}.
     */
    @Bean(name = "reviewInviteExecutor")
    @Profile("!test")
    public TaskExecutor reviewInviteExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(REVIEW_INVITE_POOL_SIZE);
        executor.setMaxPoolSize(REVIEW_INVITE_POOL_SIZE);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setKeepAliveSeconds(60);
        executor.setQueueCapacity(REVIEW_INVITE_QUEUE_CAPACITY);
        executor.setThreadNamePrefix("review-invite-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setTaskDecorator(taskContextDecorator());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.initialize();
        return executor;
    }

    /**
     * Test-profile counterpart of {@link #reviewInviteExecutor()}: the invite insert runs INLINE, so an integration
     * test that completes a guest visit observes the row the moment the completion returns (Anti-Bug §M). Same bean
     * name, mutually exclusive profile — {@code @Async("reviewInviteExecutor")} resolves in every profile and never
     * falls back to Spring's unbounded default executor.
     */
    @Bean(name = "reviewInviteExecutor")
    @Profile("test")
    public TaskExecutor syncReviewInviteExecutor() {
        return new SyncTaskExecutor();
    }

    static final int CLIENT_PHONE_ATTACH_POOL_SIZE = 2;
    static final int CLIENT_PHONE_ATTACH_QUEUE_CAPACITY = 100;

    /**
     * Pool for the after-commit retroactive phone attach ({@code ClientPhoneAttachService#attachAfterCommit}, B527 audit
     * cycle 2). An {@code AFTER_COMMIT} callback runs on the committing thread while it still holds its pooled Hikari
     * connection, so the attach's {@code REQUIRES_NEW} transaction pinned a SECOND connection per verification. It now
     * runs here: one lock + two UPDATEs per task, on a thread that holds no connection of its own.
     *
     * <p>{@code AbortPolicy}, deliberately: a rejected task is logged by the caller and left for the 30-minute sweep
     * ({@code ClientPhoneAttachSweepJob}), which attaches the same rows under the same per-phone lock — nothing is lost,
     * and running it on the caller would re-introduce the second connection. Bounded queue, {@code core == max}.
     *
     * <p><b>Shutdown.</b> {@code waitForTasksToCompleteOnShutdown} with NO {@code awaitTerminationSeconds} (so no
     * {@code *_SHUTDOWN_GRACE_SECONDS} is added to the {@code RailwayConfigTest} sum): millisecond-scale statements; a cut
     * task is picked up by the next sweep. No {@link DelegatingSecurityContextTaskExecutor}: the task is id-driven.
     * {@code @Profile("!test")} — see {@link #syncClientPhoneAttachExecutor()}.
     */
    @Bean(name = "clientPhoneAttachExecutor")
    @Profile("!test")
    public TaskExecutor clientPhoneAttachExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(CLIENT_PHONE_ATTACH_POOL_SIZE);
        executor.setMaxPoolSize(CLIENT_PHONE_ATTACH_POOL_SIZE);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setKeepAliveSeconds(60);
        executor.setQueueCapacity(CLIENT_PHONE_ATTACH_QUEUE_CAPACITY);
        executor.setThreadNamePrefix("client-phone-attach-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setTaskDecorator(taskContextDecorator());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.initialize();
        return executor;
    }

    /** Test-profile counterpart of {@link #clientPhoneAttachExecutor()}: runs INLINE so ITs stay deterministic (§M). */
    @Bean(name = "clientPhoneAttachExecutor")
    @Profile("test")
    public TaskExecutor syncClientPhoneAttachExecutor() {
        return new SyncTaskExecutor();
    }

    /** {@link #telegramDetailsExecutor()} sizing: one Telegram send at a time, a small bounded backlog. */
    static final int TELEGRAM_DETAILS_POOL_SIZE = 1;
    static final int TELEGRAM_DETAILS_QUEUE_CAPACITY = 50;

    /**
     * Pool for the one-off «booking details» Telegram message sent after a fresh link
     * ({@code LinkedBookingDetailsSender}). Kept OFF {@link #smsSendExecutor()} so this best-effort follow-up never
     * consumes the request-path booking-SMS / provider-cancellation budget.
     *
     * <p>{@code AbortPolicy}: a refused hand-off is logged by the sender ({@code result=DROPPED}, no PII) and dropped —
     * the guest already has the confirmation SMS (§H-2: no caller-runs for notification I/O). {@code core == max}
     * (see {@link #smsReminderExecutor()} for why a smaller core never grows); the thread dies back when idle.
     *
     * <p><b>Shutdown.</b> No drain ({@code waitForTasksToCompleteOnShutdown = false}, no
     * {@code *_SHUTDOWN_GRACE_SECONDS}): an abandoned details message is an accepted loss, so this pool adds nothing
     * to the sequential shutdown budget above. No security-context wrapper: the task carries ids only.
     * {@code @Profile("!test")} — see {@link #syncTelegramDetailsExecutor()}.
     */
    @Bean(name = "telegramDetailsExecutor")
    @Profile("!test")
    public TaskExecutor telegramDetailsExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(TELEGRAM_DETAILS_POOL_SIZE);
        executor.setMaxPoolSize(TELEGRAM_DETAILS_POOL_SIZE);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setKeepAliveSeconds(60);
        executor.setQueueCapacity(TELEGRAM_DETAILS_QUEUE_CAPACITY);
        executor.setThreadNamePrefix("telegram-details-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setTaskDecorator(taskContextDecorator());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }

    /**
     * Test-profile counterpart of {@link #telegramDetailsExecutor()}: the send runs inline on the scheduler thread
     * that hands it off (Anti-Bug §M). Same bean name, mutually exclusive profile, so the {@code @Qualifier} in
     * {@code LinkedBookingDetailsSender} resolves in every profile.
     */
    @Bean(name = "telegramDetailsExecutor")
    @Profile("test")
    public TaskExecutor syncTelegramDetailsExecutor() {
        return new SyncTaskExecutor();
    }

    /**
     * Phase 786 (D9) — the one thread that writes {@code watch_state}, so a count is never written on the request
     * thread or inside its transaction. A full queue rejects ({@code AbortPolicy}) and {@code WatchState} drops the
     * count with a WARN. No {@code test}-profile stand-in on purpose: the off-thread write is the contract under
     * test. The decorator copies the logging MDC only: no request data goes into the alarm's Sentry event.
     */
    @Bean(name = "watchStateExecutor")
    public TaskExecutor watchStateExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(WATCH_STATE_QUEUE_CAPACITY);
        executor.setThreadNamePrefix("watch-state-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setTaskDecorator(mdcPropagatingDecorator());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(WATCH_STATE_SHUTDOWN_GRACE_SECONDS);
        executor.initialize();
        return executor;
    }

    /** {@link #telegramAccountExecutor()} sizing (phase 772, D19). */
    static final int TELEGRAM_ACCOUNT_POOL_SIZE = 1;
    static final int TELEGRAM_ACCOUNT_QUEUE_CAPACITY = 50;

    /**
     * Pool of the account Telegram messages of the outbox drain ({@code TelegramAccountDispatcher}). Its own bean so
     * Telegram never takes a thread from push, e-mail or SMS. {@code AbortPolicy}: a refused row waits in the outbox
     * without counting an attempt. No drain on shutdown (delivery is at most once), so nothing is added to the
     * shutdown budget. No security-context wrapper. {@code @Profile("!test")} — see
     * {@link #syncTelegramAccountExecutor()}.
     */
    @Bean(name = "telegramAccountExecutor")
    @Profile("!test")
    public TaskExecutor telegramAccountExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(TELEGRAM_ACCOUNT_POOL_SIZE);
        executor.setMaxPoolSize(TELEGRAM_ACCOUNT_POOL_SIZE);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setKeepAliveSeconds(60);
        executor.setQueueCapacity(TELEGRAM_ACCOUNT_QUEUE_CAPACITY);
        executor.setThreadNamePrefix("telegram-account-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setTaskDecorator(taskContextDecorator());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }

    /** Test-profile counterpart of {@link #telegramAccountExecutor()}: inline, same bean name. */
    @Bean(name = "telegramAccountExecutor")
    @Profile("test")
    public TaskExecutor syncTelegramAccountExecutor() {
        return new SyncTaskExecutor();
    }

    @Override
    public AsyncUncaughtExceptionHandler getAsyncUncaughtExceptionHandler() {
        return (ex, method, params) ->
                log.error("Uncaught async exception in {}.{}(): {}",
                        method.getDeclaringClass().getSimpleName(), method.getName(), ex.getClass().getName(), ex);
    }
}
