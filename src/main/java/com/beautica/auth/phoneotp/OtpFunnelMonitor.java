package com.beautica.auth.phoneotp;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.WatchState;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Set;

/**
 * Phone-first hardening B8 — SMS-code funnel alerts without a metrics backend: every 10 min reads the cumulative
 * {@value PhoneOtpService#SEND_METRIC} / {@value PhoneOtpService#VERIFY_METRIC} counters, keeps one snapshot per run
 * for 24 h, and logs ONE {@code ERROR} per tripped rule (Sentry issue alert, the {@code RecipientInvalidSpikeAlarm} /
 * phase 441 pattern):
 * <ul>
 *   <li>{@code otp-send-errors}: provider errors (incl. ambiguous) above {@value #MAX_ERROR_SHARE_PERCENT} % of the
 *       send attempts of the last hour;</li>
 *   <li>{@code otp-verify-ratio}: successful verifies below {@value #MIN_VERIFY_RATIO_PERCENT} % of delivered sends
 *       over the last hour;</li>
 *   <li>{@code otp-send-spike}: delivered sends of the last hour above {@value #SPIKE_FACTOR}× the hourly mean of
 *       the 23 h before it.</li>
 * </ul>
 * These three need at least {@value #MIN_SENDS} sends in the hour (no alert on a quiet night). In memory, per
 * instance, lost on restart (single Railway instance). Logs carry counts only — never a phone, never a code.
 *
 * <p>Phase 788 (REL-39) — a fourth check without that minimum, read from {@code phone_otps} so it survives a restart:
 * none of the {@value #RECENT_NUMBERS} most recent different numbers that were sent a code confirmed one
 * ({@code service=otp reason=none_confirmed}), at most once per {@link #NONE_CONFIRMED_COOLDOWN}, the cooldown kept in
 * {@code watch_state}.
 */
@Component
public class OtpFunnelMonitor {

    private static final Logger log = LoggerFactory.getLogger(OtpFunnelMonitor.class);

    static final int SNAPSHOTS_PER_HOUR = 6;
    static final int SNAPSHOTS_KEPT = 24 * SNAPSHOTS_PER_HOUR + 1;
    static final int MIN_SENDS = 20;
    static final int MAX_ERROR_SHARE_PERCENT = 20;
    static final int MIN_VERIFY_RATIO_PERCENT = 30;
    static final int SPIKE_FACTOR = 3;
    static final int RECENT_NUMBERS = 3;
    public static final Duration CODE_WINDOW = Duration.ofHours(24);
    /** D4: a code younger than this is not yet a failure (it lives 10 min); a confirmed one counts at once (D7). */
    public static final Duration FRESH_CODE = Duration.ofMinutes(20);
    static final Duration NONE_CONFIRMED_COOLDOWN = Duration.ofHours(6);
    static final String NONE_CONFIRMED_ROW = "otp:none_confirmed";
    private static final Set<String> SEND_ERROR_RESULTS = Set.of(
            PhoneOtpService.SendResult.PROVIDER_ERROR.tag(), PhoneOtpService.SendResult.AMBIGUOUS.tag());

    /** Cumulative totals at one run. */
    record Snapshot(double sendOk, double sendErrors, double verifyOk) {
    }

    private final MeterRegistry meterRegistry;
    private final PhoneOtpRepository phoneOtpRepository;
    private final WatchState watchState;
    private final Clock clock;
    private final Deque<Snapshot> history = new ArrayDeque<>();

    public OtpFunnelMonitor(MeterRegistry meterRegistry, PhoneOtpRepository phoneOtpRepository,
                            WatchState watchState, Clock clock) {
        this.meterRegistry = meterRegistry;
        this.phoneOtpRepository = phoneOtpRepository;
        this.watchState = watchState;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.otp-funnel-monitor.fixed-delay-ms:600000}",
            initialDelayString = "${app.otp-funnel-monitor.fixed-delay-ms:600000}")
    public void evaluate() {
        record(readTotals());
        checkNoneConfirmed();
    }

    private void checkNoneConfirmed() {
        Instant now = clock.instant();
        var recent = phoneOtpRepository.recentNumbers(now.minus(CODE_WINDOW), now.minus(FRESH_CODE), RECENT_NUMBERS);
        if (recent.getNumbers() < RECENT_NUMBERS || recent.getConfirmed() > 0
                || !watchState.claimAlert(NONE_CONFIRMED_ROW, now, NONE_CONFIRMED_COOLDOWN)) {
            return;
        }
        ExternalCallFailure.of("otp", "funnel")
                .reason("none_confirmed")
                .detail("numbers=" + recent.getNumbers() + " confirmed=" + recent.getConfirmed())
                .log(log);
    }

    /** Package-private seam: appends one snapshot and evaluates the rules against the kept history. */
    synchronized void record(Snapshot now) {
        history.addLast(now);
        while (history.size() > SNAPSHOTS_KEPT) {
            history.removeFirst();
        }
        if (history.size() <= SNAPSHOTS_PER_HOUR) {
            return;
        }
        Snapshot hourAgo = nthFromEnd(SNAPSHOTS_PER_HOUR);
        double sends = now.sendOk() - hourAgo.sendOk();
        double errors = now.sendErrors() - hourAgo.sendErrors();
        double verifies = now.verifyOk() - hourAgo.verifyOk();
        if (sends + errors < MIN_SENDS) {
            return;
        }
        checkErrorShare(sends, errors);
        checkVerifyRatio(sends, verifies);
        checkSpike(sends, hourAgo);
    }

    private void checkErrorShare(double sends, double errors) {
        if (errors * 100 > MAX_ERROR_SHARE_PERCENT * (sends + errors)) {
            log.error("OTP funnel alert rule=otp-send-errors lastHourSends={} lastHourErrors={}",
                    (long) sends, (long) errors);
        }
    }

    private void checkVerifyRatio(double sends, double verifies) {
        if (sends >= MIN_SENDS && verifies * 100 < MIN_VERIFY_RATIO_PERCENT * sends) {
            log.error("OTP funnel alert rule=otp-verify-ratio lastHourSends={} lastHourVerified={}",
                    (long) sends, (long) verifies);
        }
    }

    private void checkSpike(double sends, Snapshot hourAgo) {
        Snapshot oldest = history.peekFirst();
        int trailingSnapshots = history.size() - 1 - SNAPSHOTS_PER_HOUR;
        if (oldest == null || trailingSnapshots < SNAPSHOTS_PER_HOUR) {
            return; // less than one trailing hour of history: no baseline yet
        }
        double trailingHours = (double) trailingSnapshots / SNAPSHOTS_PER_HOUR;
        double hourlyMean = (hourAgo.sendOk() - oldest.sendOk()) / trailingHours;
        if (hourlyMean > 0 && sends > SPIKE_FACTOR * hourlyMean) {
            log.error("OTP funnel alert rule=otp-send-spike lastHourSends={} trailingHourlyMean={}",
                    (long) sends, Math.round(hourlyMean));
        }
    }

    private Snapshot nthFromEnd(int n) {
        Iterator<Snapshot> it = history.descendingIterator();
        Snapshot s = null;
        for (int i = 0; i <= n && it.hasNext(); i++) {
            s = it.next();
        }
        return s;
    }

    private Snapshot readTotals() {
        double sendOk = 0;
        double sendErrors = 0;
        for (Counter counter : meterRegistry.find(PhoneOtpService.SEND_METRIC).counters()) {
            String result = counter.getId().getTag("result");
            if (PhoneOtpService.SendResult.OK.tag().equals(result)) {
                sendOk += counter.count();
            } else if (SEND_ERROR_RESULTS.contains(result)) {
                sendErrors += counter.count();
            }
        }
        double verifyOk = meterRegistry.find(PhoneOtpService.VERIFY_METRIC)
                .tag("result", PhoneOtpService.VerifyResult.OK.tag())
                .counters().stream().mapToDouble(Counter::count).sum();
        return new Snapshot(sendOk, sendErrors, verifyOk);
    }
}
