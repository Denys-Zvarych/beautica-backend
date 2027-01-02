package com.beautica.common.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 789 (D1, D2, REL-40) — "nothing passed since N refusals" for a setting of ours (bot check, sign-in client).
 * Counts as {@link RefusalAlarm} does, on {@link WatchState}: one streak per row {@code service[:page]:reason}, refusals
 * of the last {@value #WINDOW_HOURS} h. At the limit one ERROR line of {@link ExternalCallFailure}, then at most one per
 * reason in {@value #COOLDOWN_HOURS} h. The line carries fixed words and counts only. Both methods return at once and
 * never throw.
 */
@Component
public class SettingRefusalAlarm {

    static final int WINDOW_HOURS = 72;
    static final int COOLDOWN_HOURS = 6;
    private static final Duration WINDOW = Duration.ofHours(WINDOW_HOURS);
    private static final Duration COOLDOWN = Duration.ofHours(COOLDOWN_HOURS);
    /** Past the limit the pause is not claimed again for every refusal (phase 789 D11). */
    private static final Duration CLAIM_RETRY = Duration.ofMinutes(1);
    /** A second instance (deploy overlap) counts into the same rows, so a closed streak is reset again after this. */
    private static final Duration RESET_RECHECK = Duration.ofMinutes(1);
    private static final Logger log = LoggerFactory.getLogger(SettingRefusalAlarm.class);

    private final WatchState watchState;
    private final Clock clock;
    /** Row name to the last accepted reset; no entry = a streak may be open. Guarded by {@code this} for writes. */
    private final Map<String, Instant> closed = new ConcurrentHashMap<>();
    /** Cooldown row to the last claim attempt. */
    private final Map<String, Instant> claimTried = new ConcurrentHashMap<>();

    public SettingRefusalAlarm(WatchState watchState, Clock clock) {
        this.watchState = watchState;
        this.clock = clock;
    }

    /**
     * One success: the streaks of these reasons start again.
     *
     * @param page {@code null} when the service has one streak per reason
     */
    public void passed(String service, String page, List<String> reasons) {
        Instant at = clock.instant();
        List<String> names = reasons.stream().map(reason -> row(service, page, reason)).toList();
        if (names.stream().noneMatch(name -> mayBeOpen(name, at))) {
            return;
        }
        // One step with refused(): its count is queued either before this reset or after the mark is written.
        synchronized (this) {
            List<String> open = names.stream().filter(name -> mayBeOpen(name, at)).toList();
            if (!open.isEmpty() && watchState.submit(() -> watchState.resetStreaks(open, at))) {
                open.forEach(name -> closed.put(name, at));
            }
        }
    }

    /**
     * One refusal that a wrong setting of ours would produce.
     *
     * @param page  {@code null} when the service has one streak per reason
     * @param limit refusals without a success that raise the alarm
     */
    public void refused(String service, String page, String reason, int limit) {
        Instant at = clock.instant();
        String name = row(service, page, reason);
        synchronized (this) {
            closed.remove(name);
            watchState.submit(() -> {
                int streak = watchState.countRefused(name, at, WINDOW);
                // The cooldown row has no page: one event per reason, whichever page reached the limit.
                if (streak >= limit && claim(service + "-alarm:" + reason, at)) {
                    ExternalCallFailure.of(service, "verify")
                            .reason(reason)
                            .detail(detail(page, streak))
                            .log(log);
                }
            });
        }
    }

    private boolean mayBeOpen(String name, Instant at) {
        Instant closedAt = closed.get(name);
        return closedAt == null || !at.isBefore(closedAt.plus(RESET_RECHECK));
    }

    private boolean claim(String cooldownRow, Instant at) {
        Instant tried = claimTried.get(cooldownRow);
        if (tried != null && at.isBefore(tried.plus(CLAIM_RETRY))) {
            return false;
        }
        boolean granted = watchState.claimAlert(cooldownRow, at, COOLDOWN);
        claimTried.put(cooldownRow, at);
        return granted;
    }

    /**
     * The words between count and page keep {@code PiiRedactor} from reading a count of 4 to 6 digits as the code of
     * {@code otp_send} (it looks 20 characters around the word).
     */
    private static String detail(String page, int streak) {
        return "streak=" + streak + (page == null ? "" : " without_any_success page=" + page);
    }

    private static String row(String service, String page, String reason) {
        return service + (page == null ? "" : ":" + page) + ":" + reason;
    }
}
