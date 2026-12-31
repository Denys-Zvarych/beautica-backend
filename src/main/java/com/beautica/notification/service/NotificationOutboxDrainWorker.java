package com.beautica.notification.service;

import com.beautica.booking.entity.Booking;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.notification.crypto.OutboxPayloadCipher;
import com.beautica.notification.entity.NotificationOutboxEntry;
import com.beautica.notification.entity.OutboxEventType;
import com.beautica.notification.entity.OutboxStatus;
import com.beautica.notification.inapp.push.InAppPushDispatcher;
import com.beautica.notification.repository.NotificationOutboxRepository;
import com.beautica.notification.sms.SmsBackpressureException;
import com.beautica.notification.sms.SmsDeliveryAmbiguousException;
import com.beautica.notification.sms.SmsDeliveryException;
import com.beautica.notification.telegram.account.TelegramAccountDispatcher;
import com.beautica.user.security.TelegramLinkedMailer;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
@Slf4j
public class NotificationOutboxDrainWorker {

    // Track 24.x auto-confirm: doCreateBooking now enqueues NEW_BOOKING + STATUS_CHANGED
    // atomically on every booking creation (previously the STATUS_CHANGED half only landed
    // later, on a separate provider /confirm request, naturally time-spreading the two events).
    // That doubles outbox volume at peak booking moments with zero time-spread, against this
    // fixed-capacity serial drain worker — bump batch size proportionately (20 -> 50) rather
    // than shortening fixedDelay or parallelizing dispatch (which would risk SMTP/FCM rate
    // limits and the retry/DEAD-row semantics phase 2 relies on). Conservative, reversible.
    private static final int BATCH_SIZE = 50;

    /**
     * Package-private (not {@code private}) so {@link NotificationOutboxReclaimJob} can apply
     * the exact same retry ceiling when a stranded {@code PROCESSING} row is reclaimed — a
     * reclaim counts as a delivery attempt, same as a failed dispatch here, and both paths must
     * agree on when an entry is dead-lettered.
     */
    static final int MAX_ATTEMPTS = 3;

    /**
     * Per-batch e-mail circuit breaker: after this many CONSECUTIVE {@link EmailDeliveryException}s
     * within one {@link #dispatchAll} call, the batch's remaining non-{@code INAPP_PUSH} rows are put
     * back to {@code PENDING} with their attempts untouched instead of being dispatched. Without it,
     * a Brevo outage (hanging connections, or fast rejects) walks every queued e-mail through
     * {@link #MAX_ATTEMPTS} on consecutive 5 s ticks, starving fresh booking e-mails and push rows
     * and dead-lettering the lot within minutes. There is deliberately no {@code next_attempt_at}
     * gate for these rows (V203 {@code not_before} is only for SMS backpressure, see
     * {@link #SMS_BACKPRESSURE_DEFER_SECONDS}): the deferred rows are simply retried on the next
     * tick, where the first of them is the probe that decides whether the breaker trips again.
     *
     * <p>Only transient relay failures ({@link EmailDeliveryException#isTransientSmtp()}) count; a permanent local
     * error (template render, a refused recipient) fails its row but neither counts nor resets the streak. Transient
     * SMS failures have their own breaker ({@link #SMS_BREAKER_THRESHOLD}).
     * Push rows are never deferred, and {@code claimPendingBatch} claims {@code INAPP_PUSH} rows
     * before e-mail rows, so a deferred e-mail backlog cannot starve them out of the batch.
     */
    static final int EMAIL_BREAKER_THRESHOLD = 3;

    /**
     * B520 audit-fix cycle 2 — the SMS twin of {@link #EMAIL_BREAKER_THRESHOLD}: after this many CONSECUTIVE transient
     * {@link SmsDeliveryException}s of the synchronously sent staff invite, the batch's remaining SMS rows (INVITE rows
     * and booking rows routed to guest SMS) are put back to {@code PENDING} with their attempts untouched. A separate
     * streak, so an SMSClub outage defers only SMS rows and never the e-mail rows of the same batch.
     */
    static final int SMS_BREAKER_THRESHOLD = 3;

    /** {@code last_error} of an INVITE row whose SMS outcome is unknown — finished SENT, never re-sent. */
    static final String AMBIGUOUS_SMS_ERROR = "SMS outcome unknown; not retried";

    /**
     * Seconds an SMS-backpressure-deferred row stays unclaimable (phase 390 D11, V203
     * {@code not_before}). A deferred row keeps its {@code created_at}, so without this a burst of
     * {@code >= BATCH_SIZE} deferred SMS rows would head every oldest-first batch while the SMS pool
     * stays saturated and starve newer e-mail rows. Three 5 s ticks: long enough for newer rows to be
     * claimed past them, short enough that the SMS still goes out promptly once the pool drains.
     * Only SMS deferral uses it — the e-mail breaker and push saturation keep their next-tick retry.
     */
    static final int SMS_BACKPRESSURE_DEFER_SECONDS = 15;

    /** Micrometer counter names — untagged on purpose (no addresses / entry ids in metric dimensions). */
    static final String METRIC_BREAKER_TRIPS = "notification.outbox.breaker.trips";
    static final String METRIC_DEAD = "notification.outbox.dead";
    private static final int MAX_ERROR_LENGTH = 500;

    /**
     * The event types whose dispatch consumes a {@link BookingVisit} — the ones {@link #dispatch}
     * routes through {@link #getVisit}. Kept beside the switch it mirrors: adding a visit-aware
     * case there without adding it here would leave that case resolving every visit to its lead
     * booking alone, which is the exact defect the visit resolver exists to fix.
     *
     * <p>{@code SALON_CLOSED} (Phase 269/293) and {@code MASTER_REMOVED} (Phase 298) are
     * visit-aware too, but for a DIFFERENT reason than {@code NEW_BOOKING}/{@code STATUS_CHANGED}:
     * those two are enqueued against the visit's lead booking while every sibling is still a
     * separate row to describe. {@code SALON_CLOSED}/{@code MASTER_REMOVED} are already
     * deduplicated to ONE entry per visit at enqueue time (D12 —
     * {@code NotificationOutboxService#enqueueSalonClosed}/{@code #enqueueMasterRemoved}'s caller
     * picks the representative booking), so this resolution exists only so the copy can say
     * «3 послуги» instead of naming one service out of the three that were actually declined.
     */
    private static final Set<OutboxEventType> VISIT_AWARE_EVENTS = Set.of(
            OutboxEventType.NEW_BOOKING, OutboxEventType.STATUS_CHANGED, OutboxEventType.SALON_CLOSED,
            OutboxEventType.MASTER_REMOVED,
            // Phase 431 — the performing master's decline mail names the whole visit for a whole-visit
            // decline (one row per visit, keyed to the same first item as the STATUS_CHANGED row).
            OutboxEventType.MASTER_BOOKING_DECLINED);

    /**
     * Redacts URL query strings, JWT-shaped values, and Bearer header values from
     * exception messages before persisting them to last_error. Compiled once at class
     * load — never per invocation (Fix M3 / Security MEDIUM).
     */
    private static final Pattern SENSITIVE_PATTERN = Pattern.compile(
            "\\?[^\\s]+" +
            "|[A-Za-z0-9_\\-]{20,}\\.[A-Za-z0-9_\\-]{20,}\\.[A-Za-z0-9_\\-]{20,}" +
            "|(?i)bearer\\s+[A-Za-z0-9_\\-.]+"
    );

    private final NotificationOutboxRepository outboxRepository;
    private final NotificationService notificationService;
    private final BookingRepository bookingRepository;
    private final BookingVisitResolver visitResolver;
    private final ObjectMapper objectMapper;
    private final OutboxPayloadCipher cipher;
    private final InAppPushDispatcher inAppPushDispatcher;
    private final MeterRegistry meterRegistry;
    private final RequestDecisionLoader requestDecisionLoader;
    private final TelegramLinkedMailer telegramLinkedMailer;
    private final TelegramAccountDispatcher telegramDispatcher;

    /**
     * Self-proxy reference so that {@link #drain()} (and {@link #persistResults(List)}, for
     * its per-entry {@link #persistOne(EntryResult)} calls) can call phase methods through the
     * Spring AOP proxy and have their {@code @Transactional} annotations honoured. Direct
     * {@code this.claimBatch()} calls bypass the proxy and leave {@code MANDATORY} propagation
     * on {@code claimPendingBatch()} without a surrounding transaction (Fix HIGH-4
     * self-invocation AOP bypass).
     *
     * <p>This is a deliberate, documented exception to the project's no-field-injection
     * rule. Self-proxy injection cannot be expressed as a constructor parameter (circular
     * dependency at construction time), so {@code @Lazy @Autowired} field injection is
     * the only viable pattern without a full class split.
     */
    @Autowired
    @Lazy
    private NotificationOutboxDrainWorker self;

    /**
     * Drains the outbox in three phases to prevent SMTP I/O from holding a Hikari
     * connection for the full dispatch window (Fix HIGH-4 — SMTP inside TX).
     *
     * <p><b>Phase 1</b> ({@code REQUIRES_NEW} tx): claim the batch via
     * {@code FOR UPDATE SKIP LOCKED}. Transaction commits immediately after the
     * batch is materialized in memory, releasing the DB connection.
     *
     * <p><b>Phase 2</b> ({@code NOT_SUPPORTED}): perform all SMTP/push dispatch
     * calls outside any transaction. No DB connection is held during this phase.
     * Each entry's dispatch result (SENT or DEAD) is recorded in-memory.
     *
     * <p><b>Phase 3</b> ({@code NOT_SUPPORTED} — see {@link #persistResults(List)}): persist the
     * status updates collected in phase 2, ONE independent {@code REQUIRES_NEW} transaction per
     * entry, so one entry's persistence failure cannot roll back its batch-mates' already-decided
     * outcomes.
     *
     * <p><b>Delivery semantics: at-least-once.</b> An SMTP call that times out is ambiguous — the relay
     * may have accepted the message even though the client saw a failure — and such a row is retried,
     * so one e-mail can be delivered up to {@link #MAX_ATTEMPTS} times. A stranded {@code PROCESSING}
     * row reclaimed by {@link NotificationOutboxReclaimJob} can likewise be dispatched again. Invites
     * are re-sent from the same stored (sealed) URL, so a duplicate carries the same invite token.
     * See {@link EmailDeliveryException}.
     *
     * <p>Worst-case phase 2 duration: {@code BATCH_SIZE × per-entry dispatch worst-case}. Each
     * {@code dispatch()} call makes ONE of two chains: (a) the common case — email followed by
     * push ({@code FirebaseConfig}: connect 5s + read 10s ≈ 15s). The email leg depends on the
     * transport (Phase 374): prod uses the Brevo HTTPS API ({@code app.mail.brevo-api}: connect 3s +
     * read 10s ≈ 13s — outbox mails never carry attachments, so the 30s attachment budget does not
     * apply), giving ≈ 28s per entry; local/staging use SMTP (connect 5s + read 10s + write 10s ≈ 25s,
     * {@code mail.smtp.*}), giving ≈ 40s. Or (b) a guest-DECLINED
     * entry (Phase 25.7), which sends SMS INSTEAD of email/push — since phase 390 only a hand-off to
     * {@code smsSendExecutor} (no provider I/O on this loop), so it does not raise the batch-level
     * bound. At
     * {@code BATCH_SIZE = 50}: prod 50 × 28s = 1400s (~23 min), SMTP 50 × 40s = 2000s (~33 min) worst
     * case — but zero DB connections are held during that time. {@link NotificationOutboxReclaimJob}'s
     * stale-claim threshold (production default 60 min) is set with a comfortable margin over the larger
     * ~33 min figure.
     *
     * <p><b>Test-isolation note (QA, track 25.x booking-enrichment audit, 2026-07-14).</b> The
     * period is property-driven ({@code notification.outbox.drain.fixed-delay-ms}, default
     * {@code 5000} — unchanged production behaviour) specifically so {@code application-test.yml}
     * can push it out to an effectively-never-fires interval. Every integration test that calls
     * {@code drainWorker.drain()} directly (e.g. {@code NotificationOutboxIntegrationTest},
     * {@code GuestBookingDeclineNotificationIT}, {@code ReviewLoopIT}) runs inside a full
     * {@code @SpringBootTest} context where {@code SchedulingConfig}'s real
     * {@code @EnableScheduling} bean is ALSO live — with the previous hard-coded 5s delay, this
     * background timer raced the test's own manual call over the exact same PENDING row (claim
     * uses {@code FOR UPDATE SKIP LOCKED}, so the loser's {@code claimBatch()} silently returns
     * an empty batch instead of throwing), producing a rare "expected: SENT but was: PENDING"
     * flake plus a logged {@code ObjectOptimisticLockingFailureException} when the background
     * worker's phase-3 {@code save()} later targeted a row the test had already
     * {@code deleteAll()}'d.
     *
     * <p><b>Correction (backlog, MEDIUM concurrency fix).</b> The note above's conclusion — "so
     * this was a test-infrastructure gap, not a production concurrency defect" — was wrong, and
     * is the kind of stale reasoning this correction exists to prevent being copied forward
     * again. It's true that within a single JVM, {@code fixedDelay} serializes {@code drain()}
     * against itself. But production runs on Railway, which performs <em>rolling deploys</em>:
     * the old and new instance run concurrently — each with its own live {@code @Scheduled}
     * timer — for the duration of every deploy. Nothing coordinates {@code drain()} calls
     * across instances. Before this fix, {@link #claimBatch()} only held a row lock for the
     * duration of its own short transaction and never changed the row's status, so a second
     * instance's claim — arriving after the first instance's claim transaction committed but
     * before it finished dispatch — would re-claim and re-dispatch the same notification. The
     * fix: {@link com.beautica.notification.repository.NotificationOutboxRepository#claimPendingBatch(int)}
     * now flips the row to {@code PROCESSING} atomically, in the same statement as the claim, so
     * it is excluded from every other claimer — same instance or a different one — the instant
     * this phase's transaction commits. {@link NotificationOutboxReclaimJob} is the paired
     * safety net that recovers a row stranded in {@code PROCESSING} by a crashed instance.
     */
    @Scheduled(fixedDelayString = "${notification.outbox.drain.fixed-delay-ms:5000}",
               initialDelayString = "${notification.outbox.drain.initial-delay-ms:0}")
    public void drain() {
        // Calls via `self` so each phase method runs through the Spring AOP proxy
        // and its @Transactional annotation is honoured (self-invocation bypass fix).
        List<NotificationOutboxEntry> batch = self.claimBatch();
        if (batch.isEmpty()) return;

        List<EntryResult> results = self.dispatchAll(batch);

        self.persistResults(results);
    }

    /**
     * Phase 1 — claim a batch of PENDING rows inside a short {@code REQUIRES_NEW}
     * transaction. The transaction commits as soon as this method returns.
     *
     * <p>The claim itself flips each row to {@code PROCESSING} atomically (see
     * {@link com.beautica.notification.repository.NotificationOutboxRepository#claimPendingBatch(int)}),
     * so once this method returns, every returned entry is durably unavailable to any other
     * claimer — on this instance or any other — regardless of how long phases 2/3 take.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<NotificationOutboxEntry> claimBatch() {
        return outboxRepository.claimPendingBatch(BATCH_SIZE);
    }

    /**
     * Phase 2 — dispatch all entries with no open DB transaction.
     * SMTP/push I/O runs here; connections are never held during this phase.
     * Returns the same entry objects annotated with their dispatch outcomes so
     * that Phase 3 can persist them without a second DB round-trip per entry.
     *
     * <p><b>Every DB read this phase makes happens in the pre-load block below, before the dispatch
     * loop starts</b> — including the {@code INAPP_PUSH} feed rows, their recipients, the recipients'
     * active device tokens and the rendered push copy ({@link InAppPushDispatcher#prepare}, a bounded
     * number of statements for the whole batch). The push hand-off passes the pre-loaded tokens, so
     * it triggers no lookup on the drain thread; the only DB read after the hand-off is the one indexed
     * ownership re-check query per recipient that {@link PushNotificationService#sendToDevices} runs on
     * {@code pushExecutor}.
     * That is the whole point of the phase: once the loop begins, each iteration
     * can block for ~40 s on SMTP + FCM, and holding (or re-acquiring) a Hikari connection across
     * that window is what the three-phase split exists to prevent. The visit hydration was briefly
     * done per entry, inside the loop — up to 50 connection check-outs interleaved with the SMTP
     * calls, and two of them per created visit, since a visit enqueues both {@code NEW_BOOKING} and
     * {@code STATUS_CHANGED} against the same lead booking. It is batched here for the same reason
     * the booking cache is: one statement for the whole batch, none after dispatch begins.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<EntryResult> dispatchAll(List<NotificationOutboxEntry> batch) {
        // Pre-load all booking IDs in one query to avoid N+1 (Fix Perf HIGH).
        Set<UUID> bookingIds = batch.stream()
                // INAPP_PUSH's aggregate_id is a feed-row id, not a booking id (phase 339);
                // REQUEST_DECIDED's is the requester's user id (phase 491).
                .filter(e -> e.getEventType() != OutboxEventType.INVITE
                        && e.getEventType() != OutboxEventType.INAPP_PUSH
                        && e.getEventType() != OutboxEventType.REQUEST_DECIDED
                        // Phase 772: a feed-row id / a user id, not a booking id.
                        && e.getEventType() != OutboxEventType.INAPP_TELEGRAM
                        && e.getEventType() != OutboxEventType.TELEGRAM_LINKED_EMAIL)
                .map(NotificationOutboxEntry::getAggregateId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        Map<UUID, Booking> bookingCache = bookingRepository.findAllByIdsWithGraph(new ArrayList<>(bookingIds))
                .stream()
                .collect(Collectors.toMap(Booking::getId, b -> b));

        // Second (and last) pre-load: the chained sibling rows of every visit this batch touches,
        // in ONE query — see BookingVisitResolver#hydrate. Keyed by appointment id, so the two
        // outbox rows of one visit share a single hydration instead of querying twice.
        Map<UUID, List<Booking>> visitSiblings = visitResolver.hydrate(visitAwareLeads(batch, bookingCache));

        // Third pre-load: every INAPP_PUSH entry of the batch resolved to a ready-to-send push in a
        // bounded number of statements (rows, recipients, device tokens — one each — then one batch
        // assembler call for all recipients), never per entry or per recipient. See InAppPushDispatcher#prepare.
        // A failure here must cost ONLY the INAPP_PUSH entries (each failed below, attempt + 1) — the
        // batch's e-mail entries do not depend on it and must still be dispatched.
        Map<UUID, InAppPushDispatcher.PushPlan> pushPlans = Map.of();
        String pushPrepareError = null;
        try {
            pushPlans = inAppPushDispatcher.prepare(feedRowIds(batch, OutboxEventType.INAPP_PUSH));
        } catch (RuntimeException e) {
            pushPrepareError = e.getClass().getSimpleName();
            log.warn("INAPP_PUSH prepare failed, failing only the push entries of this batch: {}", pushPrepareError);
        }

        // Phase 772: the Telegram twin of the push block; a failure fails only the Telegram entries (D19).
        Map<UUID, TelegramAccountDispatcher.Plan> telegramPlans = Map.of();
        String telegramPrepareError = null;
        var telegramIds = feedRowIds(batch, OutboxEventType.INAPP_TELEGRAM);
        if (!telegramIds.isEmpty()) {
            try {
                telegramPlans = telegramDispatcher.prepare(telegramIds);
            } catch (RuntimeException e) {
                telegramPrepareError = e.getClass().getSimpleName();
                log.warn("INAPP_TELEGRAM prepare failed, failing only the Telegram entries of this batch: {}",
                        telegramPrepareError);
            }
        }

        // Fourth pre-load (phase 491): the decided requests + recipients of every REQUEST_DECIDED entry,
        // at most three statements for the batch. A failure costs only those entries, like the push block.
        RequestDecisionLoader.Snapshot decisions = RequestDecisionLoader.Snapshot.EMPTY;
        String decisionLoadError = null;
        List<RequestDecisionEvent> decisionEvents = requestDecisionEvents(batch);
        if (!decisionEvents.isEmpty()) {
            try {
                decisions = requestDecisionLoader.load(decisionEvents);
            } catch (RuntimeException e) {
                decisionLoadError = e.getClass().getSimpleName();
                log.warn("REQUEST_DECIDED pre-load failed, failing only those entries of this batch: {}", decisionLoadError);
            }
        }

        List<EntryResult> results = new ArrayList<>(batch.size());
        int consecutiveEmailFailures = 0;
        int consecutiveSmsFailures = 0;
        boolean emailBreakerTripped = false;
        boolean smsBreakerTripped = false;
        int deferredSmsRows = 0;
        boolean pushSaturated = false;
        boolean smsSaturated = false;
        boolean telegramSaturated = false;
        int deferredEmailRows = 0;
        for (int i = 0; i < batch.size(); i++) {
            NotificationOutboxEntry entry = batch.get(i);
            boolean isPush = entry.getEventType() == OutboxEventType.INAPP_PUSH;
            boolean isSyncSms = entry.getEventType() == OutboxEventType.INVITE;
            // Phase 772 (D19): a Telegram row never trips, resets or waits for the e-mail and SMS breakers.
            boolean isTelegram = entry.getEventType() == OutboxEventType.INAPP_TELEGRAM;
            // isSmsRow is in-memory (pre-loaded booking): checked once a breaker/saturation flag is up, or on success.
            if (emailBreakerTripped && !isPush && !isTelegram && !isSyncSms && !isSmsRow(entry, bookingCache)) {
                // E-mail breaker open: not a delivery failure, so no attempt is counted. SMS rows (INVITE,
                // guest-SMS booking rows) never touch the relay, so they keep going (B520 audit-fix cycle 3).
                results.add(new EntryResult(entry, OutboxStatus.PENDING, entry.getAttempts(), entry.getLastError()));
                deferredEmailRows++;
                continue;
            }
            if (smsBreakerTripped && (isSyncSms || isSmsRow(entry, bookingCache))) {
                // SMS breaker open: not a delivery failure, so no attempt is counted; e-mail rows keep going.
                results.add(new EntryResult(entry, OutboxStatus.PENDING, entry.getAttempts(), entry.getLastError()));
                deferredSmsRows++;
                continue;
            }
            if (pushSaturated && isPush) {
                // Push executor full: backpressure, not a failure — no attempt counted.
                results.add(new EntryResult(entry, OutboxStatus.PENDING, entry.getAttempts(), entry.getLastError()));
                continue;
            }
            if (pushPrepareError != null && entry.getEventType() == OutboxEventType.INAPP_PUSH) {
                results.add(failedAttempt(entry, pushPrepareError));
                continue;
            }
            if (telegramPrepareError != null && isTelegram) {
                results.add(failedAttempt(entry, telegramPrepareError));
                continue;
            }
            if (telegramSaturated && isTelegram) {
                results.add(EntryResult.deferred(entry));
                continue;
            }
            if (decisionLoadError != null && entry.getEventType() == OutboxEventType.REQUEST_DECIDED) {
                results.add(failedAttempt(entry, decisionLoadError));
                continue;
            }
            if (smsSaturated && isSmsRow(entry, bookingCache)) {
                // SMS pool already pushed back this tick: defer without resubmitting — no attempt counted.
                results.add(EntryResult.deferred(entry));
                continue;
            }
            try {
                dispatch(entry, bookingCache, visitSiblings, pushPlans, telegramPlans, decisions);
                results.add(new EntryResult(entry, OutboxStatus.SENT, entry.getAttempts(), null));
                if (isSyncSms) {
                    consecutiveSmsFailures = 0;
                } else if (!isPush && !isTelegram && !isSmsRow(entry, bookingCache)) {
                    // A guest-SMS booking row never touched the relay, so its success says nothing about e-mail
                    // health; it resets neither counter (its async SMS outcome is not observed here).
                    consecutiveEmailFailures = 0;
                }
            } catch (SmsDeliveryAmbiguousException e) {
                // B520 audit-fix cycle 2 (ReviewInviteSendJob precedent): the request was on the wire and SMSClub may
                // already have billed and delivered it — a retry would be a duplicate paid SMS. Final: SENT, at most
                // once. Still a provider stall, so it counts toward the SMS breaker.
                results.add(new EntryResult(entry, OutboxStatus.SENT, entry.getAttempts() + 1, AMBIGUOUS_SMS_ERROR));
                log.warn("Outbox SMS outcome unknown [{}], not retried: {}", entry.getId(), e.getClass().getSimpleName());
                if (++consecutiveSmsFailures >= SMS_BREAKER_THRESHOLD) {
                    smsBreakerTripped = true;
                }
            } catch (SmsBackpressureException e) {
                // Phase 390 (perf LOW-1): same shape as the push branch below — an SMS pushback must not
                // stall the e-mail rows behind it. Defer this row and the batch's later SMS rows only.
                log.warn("SMS executor backpressure at outbox entry [{}] — deferring remaining SMS entries "
                        + "without counting an attempt: {}", entry.getId(), e.getClass().getSimpleName());
                smsSaturated = true;
                results.add(EntryResult.deferred(entry));
            } catch (RejectedExecutionException e) {
                // Spring's TaskRejectedException (what @Async actually throws) extends it.
                // NOTE: this catch is not push-specific — a RejectedExecutionException from ANY
                // executor reached by dispatch(...), the e-mail executor included (AbortPolicy), lands
                // here too and is deliberately handled the same way: the entry and the rest of the
                // batch are re-queued without counting an attempt (so a persistently saturated
                // e-mail executor is retried every tick and never walks the row to DEAD).
                // Backpressure, not a delivery failure: the push executor (AbortPolicy, bounded queue)
                // is saturated. Counting this as an attempt would walk healthy rows to DEAD during a
                // burst, so this entry and every not-yet-dispatched one go back to PENDING with their
                // attempts untouched, and the rest of the batch is NOT dispatched — the next tick
                // retries them once the executor has drained.
                if (isTelegram) {
                    // Its own bounded executor: wait out the defer window without counting an attempt.
                    telegramSaturated = true;
                    results.add(EntryResult.deferred(entry));
                    continue;
                }
                if (isPush) {
                    // Push rows are claimed first; a full push executor must not stall the e-mail rows
                    // behind them. Defer only the push rows (this one and the later ones) and keep going.
                    log.warn("Push executor saturated at outbox entry [{}] — deferring remaining push entries "
                            + "without counting an attempt: {}", entry.getId(), e.getClass().getSimpleName());
                    pushSaturated = true;
                    results.add(new EntryResult(entry, OutboxStatus.PENDING, entry.getAttempts(), entry.getLastError()));
                    continue;
                }
                log.warn("Executor saturated at outbox entry [{}] — re-queueing {} entries without "
                        + "counting an attempt: {}", entry.getId(), batch.size() - i, e.getClass().getSimpleName());
                requeueRemaining(batch, i, results);
                break;
            } catch (Exception e) {
                int next = entry.getAttempts() + 1;
                String error = sanitizeAndTruncate(e.getMessage(), MAX_ERROR_LENGTH);
                OutboxStatus status = next >= MAX_ATTEMPTS ? OutboxStatus.DEAD : OutboxStatus.PENDING;
                results.add(new EntryResult(entry, status, next, error));
                log.warn("Outbox dispatch failed [{}] attempt {}/{}: {}",
                        entry.getId(), next, MAX_ATTEMPTS, e.getClass().getSimpleName());
                if (e instanceof SmsDeliveryException sde) {
                    if (sde.isTransient() && ++consecutiveSmsFailures >= SMS_BREAKER_THRESHOLD) {
                        smsBreakerTripped = true;
                    }
                } else if (isTransientEmailFailure(e) && ++consecutiveEmailFailures >= EMAIL_BREAKER_THRESHOLD) {
                    emailBreakerTripped = true;
                }
            }
        }
        results.stream().filter(r -> r.status() == OutboxStatus.DEAD).forEach(r -> {
            meterRegistry.counter(METRIC_DEAD).increment();
            alertDead(r.entry(), r.attempts());
        });
        if (emailBreakerTripped) {
            meterRegistry.counter(METRIC_BREAKER_TRIPS).increment();
            // Counts only — never addresses or entry payloads.
            log.warn("Outbox e-mail circuit breaker tripped after {} consecutive delivery failures; "
                    + "{} remaining e-mail rows of this batch re-queued without counting an attempt",
                    EMAIL_BREAKER_THRESHOLD, deferredEmailRows);
        }
        if (smsBreakerTripped) {
            meterRegistry.counter(METRIC_BREAKER_TRIPS).increment();
            log.warn("Outbox SMS circuit breaker tripped after {} consecutive delivery failures; "
                    + "{} remaining SMS rows of this batch re-queued without counting an attempt",
                    SMS_BREAKER_THRESHOLD, deferredSmsRows);
        }
        return results;
    }

    /**
     * Phase 668 D5 — the single ERROR (Sentry) line for a row that gave up. {@code detail} carries only the event
     * type and attempt count: never the entry id, the last error text or a recipient.
     */
    private static void alertDead(NotificationOutboxEntry entry, int attempts) {
        ExternalCallFailure.of("outbox", "dispatch").reason("dead_letter")
                .detail("event=" + entry.getEventType().name() + " attempts=" + attempts).log(log);
    }

    /** Whether a dispatch failure is a transient e-mail relay failure, the only kind the e-mail breaker counts. */
    private static boolean isTransientEmailFailure(Exception e) {
        return e instanceof EmailDeliveryException ede && ede.isTransientSmtp();
    }

    /** One counted failed attempt: PENDING for a retry, DEAD once {@code MAX_ATTEMPTS} is reached. */
    private static EntryResult failedAttempt(NotificationOutboxEntry entry, String error) {
        int next = entry.getAttempts() + 1;
        OutboxStatus status = next >= MAX_ATTEMPTS ? OutboxStatus.DEAD : OutboxStatus.PENDING;
        log.warn("Outbox dispatch failed [{}] attempt {}/{}: {}", entry.getId(), next, MAX_ATTEMPTS, error);
        return new EntryResult(entry, status, next, error);
    }

    /**
     * Whether this row's dispatch would hand an SMS to the SMS pool — decided by
     * {@link NotificationService#routesToLinkGuestSms}, the owner of that routing, on the pre-loaded
     * lead booking (no DB read). Rows whose aggregate is not a cached booking (INVITE, INAPP_PUSH, a
     * missing booking) are never SMS rows.
     */
    private boolean isSmsRow(NotificationOutboxEntry entry, Map<UUID, Booking> bookingCache) {
        Booking lead = bookingCache.get(entry.getAggregateId());
        return lead != null && notificationService.routesToLinkGuestSms(entry.getEventType(), lead);
    }

    /** Marks {@code batch[from..]} PENDING with attempts unchanged — see the rejection catch above. */
    private static void requeueRemaining(List<NotificationOutboxEntry> batch, int from, List<EntryResult> results) {
        for (NotificationOutboxEntry entry : batch.subList(from, batch.size())) {
            results.add(new EntryResult(entry, OutboxStatus.PENDING, entry.getAttempts(), entry.getLastError()));
        }
    }

    /**
     * Phase 491 — the parsed payloads of the batch's {@code REQUEST_DECIDED} entries, the pre-load input.
     * An unreadable payload is left out here; {@link #requestDecisionEvent} raises it inside the loop,
     * where the failure is attributed to that one entry rather than to the batch.
     */
    private List<RequestDecisionEvent> requestDecisionEvents(List<NotificationOutboxEntry> batch) {
        List<RequestDecisionEvent> events = new ArrayList<>();
        for (NotificationOutboxEntry entry : batch) {
            if (entry.getEventType() != OutboxEventType.REQUEST_DECIDED) {
                continue;
            }
            try {
                events.add(requestDecisionEvent(entry));
            } catch (IllegalStateException e) {
                log.warn("Outbox entry [{}] has an unreadable REQUEST_DECIDED payload", entry.getId());
            }
        }
        return events;
    }

    private RequestDecisionEvent requestDecisionEvent(NotificationOutboxEntry entry) {
        try {
            return RequestDecisionEvent.parse(readPayload(entry));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(e.getMessage() + " (entry " + entry.getId() + ")");
        }
    }

    /** The feed-row ids ({@code aggregate_id}) of the batch's entries of one feed-row event type. */
    private static List<UUID> feedRowIds(List<NotificationOutboxEntry> batch, OutboxEventType type) {
        return batch.stream()
                .filter(e -> e.getEventType() == type)
                .map(NotificationOutboxEntry::getAggregateId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    /**
     * Phase 3 — persist the dispatch outcomes, one entry per independent
     * {@code REQUIRES_NEW} transaction (via {@link #persistOne(EntryResult)}, called through
     * the {@code self} proxy so its {@code @Transactional} is honoured).
     *
     * <p><b>Per-entry isolation (MEDIUM concurrency fix, second half).</b> Previously every
     * entry's status write shared ONE {@code REQUIRES_NEW} transaction with a single flush at
     * commit. PostgreSQL aborts an entire transaction on the first statement-level error within
     * it — so one entry's write failure (e.g. its row was concurrently deleted by
     * {@link #purgeStaleOutboxRows()}, or any other transient fault) poisoned that shared
     * connection and rolled back every OTHER entry's status write in the same batch too. Those
     * other entries — which may have dispatched successfully — would then be re-claimed and
     * re-dispatched on the next tick, because their {@code SENT}/{@code DEAD} outcome was never
     * durably recorded. Giving each entry its own transaction means one entry's failure can only
     * ever cost that one entry (it stays {@code PROCESSING} until
     * {@link NotificationOutboxReclaimJob} reclaims it) — never its batch-mates.
     *
     * <p>A failure here is caught, not rethrown: this method must not let one entry's exception
     * abort the loop before its siblings get their chance to persist.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void persistResults(List<EntryResult> results) {
        for (EntryResult result : results) {
            try {
                self.persistOne(result);
            } catch (Exception e) {
                log.error("Failed to persist outbox result [{}] (target status={}): {}",
                        result.entry().getId(), result.status(), e.getClass().getSimpleName());
            }
        }
    }

    /**
     * Persists a single entry's dispatch outcome inside its own short {@code REQUIRES_NEW}
     * transaction — see {@link #persistResults(List)} for why isolation matters. Applies the
     * computed status fields directly to the entity object (re-attached to the new session by
     * JPA merge semantics on save, or flushed via dirty-checking if still managed) and flushes
     * immediately so any failure surfaces from this call, not from a later implicit flush.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void persistOne(EntryResult result) {
        NotificationOutboxEntry entry = result.entry();
        entry.setStatus(result.status());
        entry.setAttempts(result.attempts());
        entry.setLastError(result.lastError());
        outboxRepository.saveAndFlush(entry);
        if (result.deferClaim()) {
            // Same REQUIRES_NEW tx as the PENDING write above: the row is never PENDING-and-undeferred.
            outboxRepository.deferPendingRow(entry.getId(), SMS_BACKPRESSURE_DEFER_SECONDS);
        }
    }

    /**
     * Lightweight value object carrying dispatch outcome for one outbox entry. {@code deferClaim}
     * marks an SMS- or Telegram-backpressure deferral whose claim eligibility {@link #persistOne} pushes
     * {@link #SMS_BACKPRESSURE_DEFER_SECONDS} into the future (phase 390 D11); {@code false} for
     * every other outcome, which therefore persists exactly as before.
     */
    private record EntryResult(NotificationOutboxEntry entry, OutboxStatus status, int attempts, String lastError,
                               boolean deferClaim) {

        EntryResult(NotificationOutboxEntry entry, OutboxStatus status, int attempts, String lastError) {
            this(entry, status, attempts, lastError, false);
        }

        /** Back to PENDING, attempts and last error untouched, claimable again only after the defer window. */
        static EntryResult deferred(NotificationOutboxEntry entry) {
            return new EntryResult(entry, OutboxStatus.PENDING, entry.getAttempts(), entry.getLastError(), true);
        }
    }

    private static final Duration OUTBOX_RETENTION = Duration.ofDays(30);
    /** Rows per purge batch; each batch is its own short transaction. */
    static final int PURGE_BATCH_SIZE = 1000;
    /** Per-run ceiling (100k rows); any remainder is picked up by the next daily run. */
    static final int PURGE_MAX_BATCHES = 100;
    private static final List<String> PURGE_STATUSES = List.of(OutboxStatus.SENT.name(), OutboxStatus.DEAD.name());

    /**
     * Purges terminal outbox rows (SENT or DEAD) older than 30 days.
     *
     * <p>Runs daily at 03:00 to prevent unbounded table growth. At 100 bookings/day
     * the table would otherwise accumulate 36,500+ rows per year. The partial index
     * {@code idx_outbox_terminal_updated} (V59) makes this DELETE efficient even on
     * large tables — it pre-filters the {@code (status, updated_at)} columns.
     *
     * <p>Bulk DELETE in bounded batches ({@link NotificationOutboxRepository#deleteTerminalBatchBefore}),
     * each in its own {@code REQUIRES_NEW} transaction, so this method runs NOT_SUPPORTED: an outer
     * transaction would only pin a second connection idle for the whole loop. Stops when a batch deletes
     * fewer than {@link #PURGE_BATCH_SIZE} rows or after {@link #PURGE_MAX_BATCHES}.
     *
     * <p>Fix MEDIUM-8 PERF.
     */
    @Scheduled(cron = "0 0 3 * * *")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void purgeStaleOutboxRows() {
        Instant cutoff = Instant.now().minus(OUTBOX_RETENTION);
        int deleted;
        int batches = 0;
        long total = 0;
        do {
            deleted = outboxRepository.deleteTerminalBatchBefore(PURGE_STATUSES, cutoff, PURGE_BATCH_SIZE);
            total += deleted;
            batches++;
        } while (deleted == PURGE_BATCH_SIZE && batches < PURGE_MAX_BATCHES);
        log.info("Outbox TTL purge complete (cutoff={}, deleted={}, batches={})", cutoff, total, batches);
    }

    /**
     * The lead bookings of the batch's visit-aware entries — the input to
     * {@link BookingVisitResolver#hydrate(java.util.Collection)}. An entry whose booking is missing
     * from the cache is skipped silently here; {@link #getBooking} raises the real error for it
     * inside the loop, where the failure is attributed to that one entry rather than to the batch.
     */
    private List<Booking> visitAwareLeads(List<NotificationOutboxEntry> batch, Map<UUID, Booking> bookingCache) {
        return batch.stream()
                .filter(e -> VISIT_AWARE_EVENTS.contains(e.getEventType()) || isAggregatedClientCancel(e))
                .map(e -> bookingCache.get(e.getAggregateId()))
                .filter(Objects::nonNull)
                .toList();
    }

    private void dispatch(NotificationOutboxEntry entry, Map<UUID, Booking> bookingCache,
                          Map<UUID, List<Booking>> visitSiblings,
                          Map<UUID, InAppPushDispatcher.PushPlan> pushPlans,
                          Map<UUID, TelegramAccountDispatcher.Plan> telegramPlans,
                          RequestDecisionLoader.Snapshot decisions) {
        switch (entry.getEventType()) {
            // The two visit-aware events: one outbox row describes the WHOLE visit, so the sibling
            // booking rows are hydrated here (see BookingVisitResolver) and threaded through every
            // channel. Cardinality is untouched — still one row, one notification, N services named.
            case NEW_BOOKING      -> notificationService.notifyNewBooking(getVisit(entry, bookingCache, visitSiblings));
            // Phase 408 audit-fix cycle 2: the entry id keeps a walk-in's cancellation budget reservation idempotent
            // across a back-pressure retry (same precedent as BOOKING_RESCHEDULED below).
            case STATUS_CHANGED   -> notificationService.notifyBookingStatusChanged(
                    getVisit(entry, bookingCache, visitSiblings), entry.getId());
            case CLIENT_CANCELLED -> dispatchClientCancelled(entry, bookingCache, visitSiblings);
            case BOOKING_RESCHEDULED -> {
                Booking booking = getBooking(entry, bookingCache);
                // INFO (perf): the payload is parsed ONCE for both fields.
                Map<String, String> payload = readPayload(entry);
                if (isProviderInitiated(payload)) {
                    // Phase 431 — the entry id de-duplicates the SMS budget reservation across a
                    // back-pressure retry; the payload start collapses bursts / skips stale sends.
                    notificationService.notifyBookingRescheduledClient(
                            booking, entry.getId(), epochSecondsOrNull(payload.get(NotificationOutboxService.STARTS_AT)));
                } else {
                    notificationService.notifyBookingRescheduled(booking);
                }
            }
            // Phase 496 audit-fix cycle 1 — the registered client's receipts ride their OWN rows (NTF-49), so a failed
            // receipt retries alone and never re-sends the master's CLIENT_CANCELLED / BOOKING_RESCHEDULED e-mail.
            case CLIENT_CANCEL_RECEIPT -> notificationService.notifyClientCancelReceipt(getBooking(entry, bookingCache));
            case CLIENT_RESCHEDULE_RECEIPT ->
                    notificationService.notifyClientRescheduleReceipt(getBooking(entry, bookingCache));
            case REVIEW_REQUESTED -> notificationService.notifyReviewRequested(getBooking(entry, bookingCache));
            // Phase 431 — the performing master's own rows (own retry state, see OutboxEventType).
            case MASTER_BOOKING_RESCHEDULED -> notificationService.notifyMasterOfProviderReschedule(
                    getBooking(entry, bookingCache), actorUserIdOrNull(entry, readPayload(entry)));
            case MASTER_BOOKING_DECLINED -> notificationService.notifyMasterOfProviderDecline(
                    getVisit(entry, bookingCache, visitSiblings), actorUserIdOrNull(entry, readPayload(entry)));
            case CLOSURE_REMINDER -> notificationService.notifyClosureReminder(getBooking(entry, bookingCache));
            case SALON_CLOSED -> notificationService.notifySalonClosed(getVisit(entry, bookingCache, visitSiblings), entry.getId());
            case MASTER_REMOVED -> notificationService.notifyMasterRemoved(
                    getVisit(entry, bookingCache, visitSiblings), entry.getId());
            // Phase 339 — one Android push for one feed row; aggregate_id is the feed row id. The push
            // was rendered from live data in the pre-load block; an id with no plan is a D8 skip
            // (row gone/read, recipient gone or token-less) and is marked SENT without calling FCM.
            case INAPP_PUSH -> {
                InAppPushDispatcher.PushPlan plan = pushPlans.get(entry.getAggregateId());
                if (plan != null) {
                    inAppPushDispatcher.dispatch(plan);
                }
            }
            // Phase 491 — the requester's decision e-mail from the pre-loaded live state; a gone / changed /
            // inactive requester or request is a D3 no-op (marked SENT), decided by NotificationService.
            case REQUEST_DECIDED -> {
                RequestDecisionEvent event = requestDecisionEvent(entry);
                notificationService.notifyRequestDecided(event, decisions.target(event), decisions.recipient(event));
            }
            // Phase 494 — a registered client's 24 h / 2 h reminder e-mail (NTF-47). The booking was re-read by the
            // pre-load above; a booking deleted since the claim is a no-op (row SENT), never a retry to DEAD.
            // NotificationService decides every other skip (no longer CONFIRMED, start moved, client gone/inactive).
            case BOOKING_REMINDER -> {
                Booking booking = bookingCache.get(entry.getAggregateId());
                if (booking == null) {
                    log.debug("Skipping BOOKING_REMINDER entry [{}]: booking gone", entry.getId());
                } else {
                    Map<String, String> payload = readPayload(entry);
                    Long claimedAt = epochSecondsOrNull(payload.get(NotificationOutboxService.REMINDER_CLAIMED_AT));
                    notificationService.notifyBookingReminder(booking, reminderKind(entry, payload),
                            claimedAt == null ? null : Instant.ofEpochSecond(claimedAt));
                }
            }
            case INVITE -> dispatchStaffInvite(entry);
            case TELEGRAM_LINKED_EMAIL -> telegramLinkedMailer.send(entry.getAggregateId());
            // Phase 772: one Telegram message for one feed row; no plan is a counted skip (row SENT).
            case INAPP_TELEGRAM -> {
                TelegramAccountDispatcher.Plan plan = telegramPlans.get(entry.getAggregateId());
                if (plan != null) {
                    telegramDispatcher.dispatch(plan);
                }
            }
        }
    }

    /**
     * B520 (NTF-59) — the staff invite SMS. Phone and link are opened from the sealed payload ({@code aggregate_id} is
     * the invite row, traceability only). A pre-B520 row (no {@code phoneSealed}) is a retired e-mail invite: email
     * invites stop working at deploy (AUTH-D16), so it is finished as a no-op (SENT) rather than retried to DEAD.
     */
    private void dispatchStaffInvite(NotificationOutboxEntry entry) {
        Map<String, String> p = readJson(entry.getPayload());
        String sealedPhone = p.get(NotificationOutboxService.INVITE_PHONE_SEALED);
        if (sealedPhone == null || sealedPhone.isBlank()) {
            log.info("Skipping INVITE entry [{}]: retired e-mail invite (B520)", entry.getId());
            return;
        }
        String sealedUrl = p.get(NotificationOutboxService.INVITE_URL_SEALED);
        if (sealedUrl == null || sealedUrl.isBlank()) {
            throw new IllegalStateException(
                    "INVITE outbox payload missing inviteUrlSealed (entry " + entry.getId() + ")");
        }
        notificationService.sendStaffInviteSms(cipher.open(sealedPhone), cipher.open(sealedUrl),
                p.get(NotificationOutboxService.INVITE_SALON_NAME));
    }

    /**
     * Phase 436 — a {@code CLIENT_CANCELLED} row WITH a payload names the services one guest cancel-by-link request
     * cancelled: the provider e-mail lists exactly those (the visit's CANCELLED siblings filtered by the payload ids).
     * A payload-less row — every other caller and every pre-436 row — keeps the single-booking e-mail.
     */
    private void dispatchClientCancelled(NotificationOutboxEntry entry, Map<UUID, Booking> bookingCache,
                                         Map<UUID, List<Booking>> visitSiblings) {
        Booking lead = getBooking(entry, bookingCache);
        Set<UUID> cancelledIds = cancelledBookingIds(entry);
        if (cancelledIds.isEmpty()) {
            notificationService.notifyClientCancelled(lead);
            return;
        }
        BookingVisit visit = visitResolver.resolve(lead, visitSiblings);
        List<Booking> cancelled = visit.items().stream()
                .filter(item -> cancelledIds.contains(item.getId()))
                .toList();
        notificationService.notifyClientCancelled(cancelled.isEmpty()
                ? BookingVisit.single(lead)
                : BookingVisit.of(lead, cancelled, visit.appointmentStatus()));
    }

    private boolean isAggregatedClientCancel(NotificationOutboxEntry entry) {
        return entry.getEventType() == OutboxEventType.CLIENT_CANCELLED
                && entry.getPayload() != null && !entry.getPayload().isBlank();
    }

    /** The payload's cancelled booking ids; empty when absent. An unreadable id is skipped, never fatal. */
    private Set<UUID> cancelledBookingIds(NotificationOutboxEntry entry) {
        String ids = readPayload(entry).get(NotificationOutboxService.CANCELLED_BOOKING_IDS);
        if (ids == null || ids.isBlank()) {
            return Set.of();
        }
        Set<UUID> result = new LinkedHashSet<>();
        for (String id : ids.split(",")) {
            try {
                result.add(UUID.fromString(id.trim()));
            } catch (IllegalArgumentException e) {
                log.warn("Outbox entry [{}] has an unreadable cancelled booking id — skipped", entry.getId());
            }
        }
        return result;
    }

    /**
     * Reads the {@code BOOKING_RESCHEDULED} payload's {@code initiatedBy} field (Phase 27.3).
     * {@code true} routes the notification to the client ({@code
     * notifyBookingRescheduledClient}); {@code false} (or an absent/null payload — a PENDING row
     * written before this field existed) keeps the pre-27.3 provider-facing notification, the
     * documented backward-compatible default (see {@code NotificationOutboxService
     * #enqueueBookingRescheduled(UUID, boolean)}).
     */
    private static boolean isProviderInitiated(Map<String, String> payload) {
        return "PROVIDER".equals(payload.get("initiatedBy"));
    }

    /** Phase 494 — the {@code BOOKING_REMINDER} payload's kind; unreadable → the row fails (retry, then DEAD). */
    private static ReminderKind reminderKind(NotificationOutboxEntry entry, Map<String, String> payload) {
        String kind = payload.get(NotificationOutboxService.REMINDER_KIND);
        for (ReminderKind candidate : ReminderKind.values()) {
            if (candidate.name().equals(kind)) {
                return candidate;
            }
        }
        throw new IllegalStateException("BOOKING_REMINDER payload has an unreadable kind (entry " + entry.getId() + ")");
    }

    /** The row's JSON payload, parsed once; an absent payload is an empty map. */
    private Map<String, String> readPayload(NotificationOutboxEntry entry) {
        String payload = entry.getPayload();
        return payload == null || payload.isBlank() ? Map.of() : readJson(payload);
    }

    /**
     * Phase 431 — the acting user's id of a performing-master row, or {@code null} when absent or
     * unreadable. {@code null} is "unknown", and an unknown actor is never e-mailed (it could be the
     * master themselves).
     */
    private static UUID actorUserIdOrNull(NotificationOutboxEntry entry, Map<String, String> payload) {
        String actor = payload.get(NotificationOutboxService.ACTOR_USER_ID);
        if (actor == null) {
            return null;
        }
        try {
            return UUID.fromString(actor);
        } catch (IllegalArgumentException e) {
            log.warn("Outbox entry [{}] has an unreadable actorUserId — treating the actor as unknown", entry.getId());
            return null;
        }
    }

    /** Phase 431 — a provider reschedule's NEW start (epoch seconds), or {@code null} on a pre-431 row. */
    private static Long epochSecondsOrNull(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Resolves the cached lead booking into the full {@link BookingVisit}, purely in memory: both
     * the booking and its chained siblings were loaded by the phase-2 pre-load block, so this issues
     * no statement and takes no connection while dispatch is in flight.
     */
    private BookingVisit getVisit(NotificationOutboxEntry entry, Map<UUID, Booking> cache,
                                  Map<UUID, List<Booking>> visitSiblings) {
        return visitResolver.resolve(getBooking(entry, cache), visitSiblings);
    }

    private Booking getBooking(NotificationOutboxEntry entry, Map<UUID, Booking> cache) {
        Booking booking = cache.get(entry.getAggregateId());
        if (booking == null) {
            throw new IllegalStateException("Booking not found for outbox entry: " + entry.getId());
        }
        return booking;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> readJson(String payload) {
        try {
            // TypeReference forces Jackson to validate that every value is a String.
            // Raw Map.class would produce Map<String,Object>, allowing nested objects
            // to reach callers and produce a late ClassCastException whose message
            // includes the full nested representation (Security MEDIUM).
            return objectMapper.readValue(payload,
                    new TypeReference<Map<String, String>>() {});
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot deserialize outbox payload", e);
        }
    }

    /**
     * Strips URL query strings, JWT-shaped tokens, and Bearer header values to prevent
     * secrets appearing in last_error, then truncates to the DB column limit.
     * Uses a pre-compiled Pattern (see SENSITIVE_PATTERN) — never compiled per call.
     */
    private String sanitizeAndTruncate(String msg, int max) {
        if (msg == null) return null;
        String sanitized = SENSITIVE_PATTERN.matcher(msg).replaceAll("[REDACTED]");
        return sanitized.length() <= max ? sanitized : sanitized.substring(0, max);
    }
}
