package com.beautica.common.observability;

import io.sentry.SentryEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 441 audit-fix — shapes what {@link ExternalCallFailure} ERROR lines turn into in Sentry; the log lines
 * themselves are never touched (owner rule: every external failure stays an ERROR line).
 *
 * <ul>
 *   <li><b>Grouping.</b> The event's fingerprint becomes {@code ["external-call", service, reason]}, so every distinct
 *       (service, reason) opens its own Sentry issue (and its own "new issue" e-mail) instead of one issue for the
 *       shared message template.</li>
 *   <li><b>Volume.</b> A budget per (service, reason) with exponential backoff: the first
 *       {@link ExternalCallSentryLimitProperties#maxEventsPerWindow()} events of each window are forwarded, the rest
 *       dropped. A window that dropped anything doubles the next window's length (10m → 20m → 40m …, capped at
 *       {@link ExternalCallSentryLimitProperties#maxWindow()}); a window without drops (or a gap long enough to hold one)
 *       resets it to the base {@link ExternalCallSentryLimitProperties#window()}. A key failing non-stop therefore
 *       settles at ~5 events per day instead of ~720, while the first 5 still pass at once, so a new issue and its
 *       e-mail open within the first minute. FCM per-device fan-out, Turnstile/SMS visitor-driven rejections and a
 *       revoked provider token can no longer drain the 5k events/month quota.</li>
 *   <li><b>Suppressed count.</b> Events dropped for a key are counted; the next event forwarded for that key carries
 *       the tag {@value #TAG_SUPPRESSED}{@code =<n>} and the count restarts at zero.</li>
 * </ul>
 *
 * <p><b>Daily limit</b> (phase 794 D13, REL-49), after the window has let an event through: a key that sent nothing for
 * 5 h always passes; else it passes while the key has sent fewer than {@value #MAX_PER_KEY_PER_DAY} events in 24 h and all
 * keys together fewer than {@value #MAX_REPEATS_PER_DAY} repeats. A cut event still counts for the window, is counted as
 * suppressed and is named by one WARN per key in 24 h; the log line stays. Events without both tags get the daily limit
 * only, keyed by logger, exception class and first own stack frame, or by logger and message template; without either
 * they pass. Any fault in here lets the event pass.
 *
 * <p>The key comes from the Sentry tags {@link ExternalCallFailure#TAG_SERVICE} / {@link ExternalCallFailure#TAG_REASON}
 * (MDC set around the log call, promoted to tags by {@code SentryOptionsConfig}'s context tags) — never from the
 * message text. An event without both tags keeps its grouping and content. The {@code op} and {@code http} arguments of the
 * log line are deliberately NOT in the fingerprint or the key: the reason already names the failure class, and adding
 * them would split one outage into several issues (more "new issue" e-mails, more budgets, more quota) — they stay
 * readable in the event message.
 *
 * <p>Memory is bounded: at most {@link ExternalCallSentryLimitProperties#maxKeys()} keys, least recently used evicted
 * (an evicted key simply starts afresh at the base window, losing its backoff and suppressed count). Thread-safe: the
 * map and every per-key state are guarded by this instance's monitor; it is hit only for ERROR events, so contention
 * is negligible.
 */
@Component
@ConditionalOnProperty(name = "sentry.dsn")
public class ExternalCallSentryThrottle {

    /** Phase 795 D2 — the {@code watch_state} rows counting the alarms raised per service. */
    public static final String ALARM_ROW_PREFIX = "alarm:";
    /** Phase 795 D7 — the monthly test alarm; it is never counted. */
    public static final String SELF_TEST_SERVICE = "monitor";
    public static final String SELF_TEST_REASON = "monthly_test";

    private static final Logger log = LoggerFactory.getLogger(ExternalCallSentryThrottle.class);

    static final String FINGERPRINT_PREFIX = "external-call";
    static final String TAG_SUPPRESSED = "ext_call_suppressed";
    private static final char KEY_SEPARATOR = '\u0000';
    private static final long DROP = -1L;
    static final int MAX_PER_KEY_PER_DAY = 20;
    static final int MAX_REPEATS_PER_DAY = 40;
    private static final long DAY_MILLIS = Duration.ofHours(24).toMillis();
    /** Not 6 h: two claims 6 h apart can reach Sentry a few milliseconds closer. */
    private static final long QUIET_MILLIS = Duration.ofHours(5).toMillis();
    private static final long NEVER = Long.MIN_VALUE;
    private static final String OWN_PACKAGE = "com.beautica.";
    private static final int MAX_CAUSE_DEPTH = 16;

    private final Clock clock;
    private final int maxEventsPerWindow;
    private final long baseWindowMillis;
    private final long maxWindowMillis;
    private final Map<String, KeyState> windows;

    /** Keys of the events without both tags; bounded like {@link #windows}. */
    private final Map<String, Daily> untagged;
    /** The repeats of all keys of the last 24 h. */
    private final Ring repeats = new Ring(MAX_REPEATS_PER_DAY);

    private final ObjectProvider<WatchState> watchState;

    /** Without alarm counting: for tests that only look at fingerprints and budgets. */
    ExternalCallSentryThrottle(Clock clock, ExternalCallSentryLimitProperties properties) {
        this(clock, properties, null);
    }

    /** {@code watchState} is resolved lazily: Sentry is wired before the database is needed. */
    @Autowired
    public ExternalCallSentryThrottle(Clock clock, ExternalCallSentryLimitProperties properties,
                                      ObjectProvider<WatchState> watchState) {
        this.watchState = watchState;
        this.clock = clock;
        this.maxEventsPerWindow = properties.maxEventsPerWindow();
        this.baseWindowMillis = properties.window().toMillis();
        this.maxWindowMillis = Math.max(baseWindowMillis, properties.maxWindow().toMillis());
        int maxKeys = properties.maxKeys();
        this.windows = lru(maxKeys);
        this.untagged = lru(maxKeys);
    }

    private static <V> Map<String, V> lru(int maxKeys) {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > maxKeys;
            }
        };
    }

    /**
     * @return {@code event} (fingerprinted when it is an external-call event), or {@code null} (Sentry's "drop"
     *         contract) when a budget of its key is spent
     */
    public SentryEvent apply(SentryEvent event) {
        try {
            String service = event.getTag(ExternalCallFailure.TAG_SERVICE);
            String reason = event.getTag(ExternalCallFailure.TAG_REASON);
            if (service == null || reason == null) {
                return applyUntagged(event);
            }
            event.setFingerprints(List.of(FINGERPRINT_PREFIX, service, reason));
            if (!forward(event, tryAcquire(service + KEY_SEPARATOR + reason), service, reason)) {
                return null;
            }
            countAlarm(service, reason);
            return event;
        } catch (RuntimeException e) {
            log.warn("sentry throttle failed, event passed error={}", e.getClass().getSimpleName());
            return event;
        }
    }

    private SentryEvent applyUntagged(SentryEvent event) {
        Throwable failure = event.getThrowable();
        String key = untaggedKey(event, failure);
        if (key == null) {
            return event;
        }
        String kind = failure == null ? "-" : failure.getClass().getSimpleName();
        return forward(event, tryAcquireUntagged(key), "-", kind) ? event : null;
    }

    /** Writes the WARN of a cut (outside the lock) and the suppressed count of a passed event. */
    private static boolean forward(SentryEvent event, Verdict verdict, String service, String reason) {
        if (verdict.warnBy() != null) {
            log.warn("sentry events cut service={} reason={} by={}", service, reason, verdict.warnBy());
        }
        if (verdict.suppressed() == DROP) {
            return false;
        }
        if (verdict.suppressed() > 0) {
            event.setTag(TAG_SUPPRESSED, Long.toString(verdict.suppressed()));
        }
        return true;
    }

    /** Never the finished text; {@code null} when the event has neither an exception nor a message template. */
    private static String untaggedKey(SentryEvent event, Throwable failure) {
        if (failure != null) {
            return event.getLogger() + String.valueOf(KEY_SEPARATOR) + failure.getClass().getName()
                    + KEY_SEPARATOR + ownPlace(failure);
        }
        String template = event.getMessage() == null ? null : event.getMessage().getMessage();
        return template == null ? null : event.getLogger() + String.valueOf(KEY_SEPARATOR) + template;
    }

    private static String ownPlace(Throwable failure) {
        int depth = 0;
        for (Throwable t = failure; t != null && depth < MAX_CAUSE_DEPTH; t = t.getCause(), depth++) {
            for (StackTraceElement frame : t.getStackTrace()) {
                if (frame.getClassName().startsWith(OWN_PACKAGE)) {
                    return frame.getClassName() + "." + frame.getMethodName();
                }
            }
        }
        return "";
    }

    /**
     * Phase 795 D2: every event passed on to Sentry adds 1 for its service; returns at once. Never throws: a failed
     * count must not cost the event.
     */
    private void countAlarm(String service, String reason) {
        if (SELF_TEST_SERVICE.equals(service) && SELF_TEST_REASON.equals(reason)) {
            return;
        }
        try {
            WatchState state = watchState == null ? null : watchState.getIfAvailable();
            if (state != null) {
                Instant at = clock.instant();
                state.submit(() -> state.countOk(ALARM_ROW_PREFIX + service, at));
            }
        } catch (RuntimeException e) {
            log.warn("alarm not counted error={}", e.getClass().getSimpleName());
        }
    }

    /** Package-private for the tests: the number of keys currently tracked. */
    synchronized int trackedKeys() {
        return windows.size();
    }

    /** Package-private for the tests: the current window length of a key, or 0 when the key is not tracked. */
    synchronized long windowMillisOf(String service, String reason) {
        KeyState state = windows.get(service + KEY_SEPARATOR + reason);
        return state == null ? 0 : state.length;
    }

    /** Window first, then the daily limit; a cut event counts for the window like a passed one. */
    private synchronized Verdict tryAcquire(String key) {
        long now = clock.millis();
        KeyState state = windows.get(key);
        if (state == null) {
            state = new KeyState(now, baseWindowMillis);
            windows.put(key, state);
        } else if (now - state.start >= state.length) {
            state.roll(now, nextLength(state, now));
        }
        if (state.count >= maxEventsPerWindow) {
            state.dropped = true;
            state.daily.suppressed++;
            return new Verdict(DROP, null);
        }
        state.count++;
        return state.daily.decide(now, repeats);
    }

    private synchronized Verdict tryAcquireUntagged(String key) {
        return untagged.computeIfAbsent(key, k -> new Daily()).decide(clock.millis(), repeats);
    }

    /**
     * Doubles (up to the cap) after a window that dropped events; back to the base after a quiet window — including
     * the case where the gap since the saturated window ended is long enough to have held the doubled window empty.
     */
    private long nextLength(KeyState ended, long now) {
        if (!ended.dropped) {
            return baseWindowMillis;
        }
        long doubled = Math.min(maxWindowMillis, ended.length * 2);
        long idleSinceEnd = now - (ended.start + ended.length);
        return idleSinceEnd >= doubled ? baseWindowMillis : doubled;
    }

    /** Mutable per-key state; only touched under the throttle's monitor. */
    private static final class KeyState {
        private long start;
        private long length;
        private int count;
        private boolean dropped;
        private final Daily daily = new Daily();

        private KeyState(long start, long length) {
            this.start = start;
            this.length = length;
        }

        private void roll(long newStart, long newLength) {
            start = newStart;
            length = newLength;
            count = 0;
            dropped = false;
        }
    }

    /** @param suppressed {@link #DROP}, or the events not sent since the last one; @param warnBy set when to WARN */
    private record Verdict(long suppressed, String warnBy) {
    }

    /** One key's day; only touched under the throttle's monitor. */
    private static final class Daily {
        private final Ring sent = new Ring(MAX_PER_KEY_PER_DAY);
        private long lastSent = NEVER;
        private long lastWarn = NEVER;
        private long suppressed;

        private Verdict decide(long now, Ring repeats) {
            if (lastSent != NEVER && now - lastSent < QUIET_MILLIS) {
                String by = sent.full(now) ? "reason" : repeats.full(now) ? "all" : null;
                if (by != null) {
                    suppressed++;
                    boolean warn = lastWarn == NEVER || now - lastWarn >= DAY_MILLIS;
                    if (warn) {
                        lastWarn = now;
                    }
                    return new Verdict(DROP, warn ? by : null);
                }
                repeats.add(now);
            }
            sent.add(now);
            lastSent = now;
            long dropped = suppressed;
            suppressed = 0;
            return new Verdict(dropped, null);
        }
    }

    /** The newest times, at most {@code capacity} of them. */
    private static final class Ring {
        private final long[] times;
        private int next;

        private Ring(int capacity) {
            times = new long[capacity];
            Arrays.fill(times, NEVER);
        }

        /** Every place is taken by a time of the last 24 h. */
        private boolean full(long now) {
            return times[next] != NEVER && now - times[next] < DAY_MILLIS;
        }

        private void add(long now) {
            times[next] = now;
            next = (next + 1) % times.length;
        }
    }
}
