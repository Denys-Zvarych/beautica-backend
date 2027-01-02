package com.beautica.auth.filter;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.WatchState;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * B687 (B-E6) — makes a bucket refusal visible (CGNAT watch) without letting it flood the log: every refusal is counted
 * on {@value #METRIC}, and each bucket writes at most one INFO line per {@link #LOG_INTERVAL}, carrying how many were
 * swallowed since the previous one. The bucket name only, never the IP.
 *
 * <p>Phase 794 (D3–D7, REL-44) — refusals of one limit inside {@link #ALARM_WINDOW} (it starts at the first refusal)
 * that reach the numbers of its {@link RateLimitName.Group} raise one ERROR {@code rate-limit / many_refused_<name>},
 * at most one per {@link #ALARM_COOLDOWN}. Counting is in memory; only the cooldown is in {@code watch_state}, asked
 * on the watch thread at most once per limit and window, so a flood of 429 neither fills that queue nor reaches the
 * database. A name in a {@link RateLimitName.Group} with places also needs one of the group's rows
 * {@code rate-limit-slot:<group>:<n>} (D9, D10); without one it gives its own pause back and only a WARN is written.
 * Clients are told apart by an HMAC with a key made at start, at most {@value #MAX_CLIENTS} per window; no
 * address is kept or logged. {@link #record} never throws.
 */
@Component
public class RateLimitRefusals {

    static final String METRIC = "auth.rate_limited";
    static final Duration LOG_INTERVAL = Duration.ofSeconds(60);
    static final Duration ALARM_WINDOW = Duration.ofMinutes(10);
    static final Duration ALARM_COOLDOWN = Duration.ofHours(6);
    static final int MAX_CLIENTS = 5;
    /** The watch queue was full: how long until the alarm is tried again. */
    static final Duration QUEUE_RETRY = Duration.ofSeconds(60);
    private static final String COOLDOWN_ROW_PREFIX = "rate-limit-alarm:";
    private static final String PLACE_ROW_PREFIX = "rate-limit-slot:";
    private static final String MAC_ALGORITHM = "HmacSHA256";
    private static final int KEY_BYTES = 32;
    private static final long NEVER = Long.MIN_VALUE;
    private static final Logger log = LoggerFactory.getLogger(RateLimitRefusals.class);

    private record LogState(AtomicLong lastLoggedMillis, AtomicLong suppressed) {
    }

    /** One limit's current window; guarded by its own monitor, but for {@code quietUntilMillis}. */
    private static final class Window {
        private long startMillis = NEVER;
        private int refusals;
        /** The alarm of this window is taken: nothing more is counted until then. */
        private volatile long quietUntilMillis = NEVER;
        private final Set<Long> clients = new HashSet<>();
    }

    private final Clock clock;
    /** {@code null}: no alarm (tests of the filters alone). */
    private final ObjectProvider<WatchState> watchState;
    /** These three are filled for every name in the constructor and only read afterwards. */
    private final Map<RateLimitName, Counter> counters = new EnumMap<>(RateLimitName.class);
    private final Map<RateLimitName, LogState> states = new EnumMap<>(RateLimitName.class);
    private final Map<RateLimitName, Window> windows = new EnumMap<>(RateLimitName.class);
    /** One {@link Mac} per thread, keyed once. */
    private final ThreadLocal<Mac> macs;

    /** Without alarm. */
    RateLimitRefusals(MeterRegistry meterRegistry, Clock clock) {
        this(meterRegistry, clock, (ObjectProvider<WatchState>) null);
    }

    @Autowired
    RateLimitRefusals(MeterRegistry meterRegistry, Clock clock, ObjectProvider<WatchState> watchState) {
        this.clock = clock;
        this.watchState = watchState;
        byte[] key = new byte[KEY_BYTES];
        new SecureRandom().nextBytes(key);
        SecretKeySpec secret = new SecretKeySpec(key, MAC_ALGORITHM);
        this.macs = ThreadLocal.withInitial(() -> newMac(secret));
        for (RateLimitName limit : RateLimitName.values()) {
            counters.put(limit, meterRegistry.counter(METRIC, "bucket", limit.key()));
            states.put(limit, new LogState(new AtomicLong(NEVER), new AtomicLong()));
            windows.put(limit, new Window());
        }
    }

    /**
     * One refused request.
     *
     * @param limit     the limit that refused
     * @param clientKey who was refused (bucket key); only its HMAC is held, never logged
     */
    public void record(RateLimitName limit, String clientKey) {
        try {
            counters.get(limit).increment();
            long now = clock.millis();
            info(limit, now);
            if (watchState != null) {
                count(limit, clientKey, now);
            }
        } catch (RuntimeException e) {
            log.warn("rate-limit refusal not recorded error={}", e.getClass().getSimpleName());
        }
    }

    private void info(RateLimitName limit, long now) {
        LogState state = states.get(limit);
        long last = state.lastLoggedMillis().get();
        boolean due = last == NEVER || now - last >= LOG_INTERVAL.toMillis();
        if (due && state.lastLoggedMillis().compareAndSet(last, now)) {
            log.info("rate_limited bucket={} suppressed={}", limit.key(), state.suppressed().getAndSet(0));
        } else {
            state.suppressed().incrementAndGet();
        }
    }

    private void count(RateLimitName limit, String clientKey, long now) {
        Window window = windows.get(limit);
        if (now < window.quietUntilMillis) {
            return;
        }
        long client = digest(clientKey);
        int refusals;
        int clients;
        synchronized (window) {
            if (window.startMillis == NEVER || now - window.startMillis >= ALARM_WINDOW.toMillis()) {
                window.startMillis = now;
                window.refusals = 0;
                window.clients.clear();
            } else if (now < window.quietUntilMillis) {
                return;
            }
            window.refusals++;
            if (window.clients.size() < MAX_CLIENTS) {
                window.clients.add(client);
            }
            if (window.refusals < limit.group().refusals() || window.clients.size() < limit.group().clients()) {
                return;
            }
            window.quietUntilMillis = window.startMillis + ALARM_WINDOW.toMillis();
            refusals = window.refusals;
            clients = window.clients.size();
        }
        if (!alarm(limit, refusals, clients, Instant.ofEpochMilli(now))) {
            window.quietUntilMillis = now + QUEUE_RETRY.toMillis();
        }
    }

    /** @return {@code false} only when the watch queue did not take the task */
    private boolean alarm(RateLimitName limit, int refusals, int clients, Instant at) {
        WatchState state = watchState.getIfAvailable();
        if (state == null) {
            return true;
        }
        String reason = "many_refused_" + limit.key();
        String told = bucketed(clients);
        return state.submit(() -> {
            String pause = COOLDOWN_ROW_PREFIX + limit.key();
            if (!state.claimAlert(pause, at, ALARM_COOLDOWN)) {
                return;
            }
            try {
                if (takePlace(state, limit.group(), at)) {
                    ExternalCallFailure.of("rate-limit", "limit").reason(reason)
                            .detail("refusals=" + refusals + " clients=" + told).log(log);
                } else {
                    state.releaseAlert(pause, at);
                    log.warn("rate-limit alarm held back reason={} refusals={} clients={}", reason, refusals, told);
                }
            } catch (RuntimeException e) {
                state.releaseAlert(pause, at);
                throw e;
            }
        });
    }

    /** D10 — {@code true} for a group without places; else the first free place of the group is taken. */
    private static boolean takePlace(WatchState state, RateLimitName.Group group, Instant at) {
        if (group.places() == 0) {
            return true;
        }
        String row = PLACE_ROW_PREFIX + group.name().toLowerCase(Locale.ROOT) + ":";
        for (int place = 1; place <= group.places(); place++) {
            if (state.claimAlert(row + place, at, ALARM_COOLDOWN)) {
                return true;
            }
        }
        return false;
    }

    private static String bucketed(int clients) {
        if (clients <= 1) {
            return "1";
        }
        return clients < MAX_CLIENTS ? "2-4" : MAX_CLIENTS + "+";
    }

    private long digest(String clientKey) {
        return ByteBuffer.wrap(macs.get().doFinal(clientKey.getBytes(StandardCharsets.UTF_8))).getLong();
    }

    private static Mac newMac(SecretKeySpec secret) {
        try {
            Mac mac = Mac.getInstance(MAC_ALGORITHM);
            mac.init(secret);
            return mac;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e.getClass().getSimpleName());
        }
    }
}
