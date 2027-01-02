package com.beautica.dashboard.ops;

import com.beautica.common.observability.WatchState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Phase 795 (D6, REL-45) — when was the last morning mail accepted, in memory only, so the public health address never
 * reads the database. A job reads the {@value #ROW} row every minute; the mail job writes through {@link #accepted}.
 */
@Slf4j
@Component
public class DailyMailState {

    /** The {@code watch_state} row of the last accepted mail. */
    static final String ROW = "daily-mail";
    static final Duration MAIL_MAX_AGE = Duration.ofHours(28);
    static final Duration READ_MAX_AGE = Duration.ofMinutes(5);

    /** {@code readAt} is the last GOOD read ({@code null} when none yet); {@code failed} is the last read's outcome. */
    private record View(Instant readAt, Instant acceptedAt, boolean failed) {
    }

    private final WatchState watchState;
    private final Clock clock;
    private final Instant startedAt;
    private final AtomicReference<View> view = new AtomicReference<>(new View(null, null, false));

    public DailyMailState(WatchState watchState, Clock clock) {
        this.watchState = watchState;
        this.clock = clock;
        this.startedAt = clock.instant();
    }

    @Scheduled(fixedDelayString = "${app.daily-mail.refresh-ms:60000}",
            initialDelayString = "${app.daily-mail.refresh-initial-delay-ms:0}")
    public void refresh() {
        try {
            Instant read = watchState.row(ROW).map(WatchState.Row::lastOkAt).orElse(null);
            Instant now = clock.instant();
            view.updateAndGet(old -> new View(now, later(old.acceptedAt(), read), false));
        } catch (RuntimeException e) {
            view.updateAndGet(old -> new View(old.readAt(), old.acceptedAt(), true));
            log.warn("daily mail row not readable error={}", e.getClass().getSimpleName());
        }
    }

    /** The mail server accepted a mail at {@code at}; holds even when the row cannot be written. */
    void accepted(Instant at) {
        view.updateAndGet(old -> new View(old.readAt(), later(old.acceptedAt(), at), old.failed()));
    }

    /** The last accepted mail this instance knows of, {@code null} when none. */
    Instant acceptedAt() {
        return view.get().acceptedAt();
    }

    /**
     * True when no mail was accepted in the last 28 h or that cannot be known: the last read failed or none succeeded
     * for 5 min. Just started and not read yet: false.
     */
    boolean isStale() {
        View current = view.get();
        Instant now = clock.instant();
        if (current.failed()) {
            return true;
        }
        if (current.readAt() == null) {
            return olderThan(startedAt, now, READ_MAX_AGE);
        }
        return olderThan(current.readAt(), now, READ_MAX_AGE) || current.acceptedAt() == null
                || olderThan(current.acceptedAt(), now, MAIL_MAX_AGE);
    }

    private static boolean olderThan(Instant then, Instant now, Duration age) {
        return Duration.between(then, now).compareTo(age) > 0;
    }

    private static Instant later(Instant a, Instant b) {
        if (a == null) {
            return b;
        }
        return b == null || a.isAfter(b) ? a : b;
    }
}
