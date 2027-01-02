package com.beautica.dashboard.ops;

import com.beautica.auth.appcheck.AppCheckProofs;
import com.beautica.auth.phoneotp.OtpFunnelMonitor;
import com.beautica.common.observability.ExternalCallSentryThrottle;
import com.beautica.common.observability.JobHeartbeats;
import com.beautica.common.observability.RefusalAlarm;
import com.beautica.common.observability.WatchState;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.config.appcheck.AppCheckProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/** Phase 795 — reads {@link DailyNumbers}. A read that fails leaves its line empty and never stops the mail (D9). */
@Slf4j
@Component
@RequiredArgsConstructor
public class DailyNumbersCollector {

    static final Duration DAY = Duration.ofHours(24);
    static final Duration SILENCE_WINDOW = Duration.ofDays(60);

    private final DailyNumbersRepository repository;
    private final WatchState watchState;
    private final JobHeartbeats heartbeats;
    private final AppCheckProperties appCheck;
    private final AppCheckProofs proofs;

    public DailyNumbers collect(Instant now) {
        Instant day = now.minus(DAY);
        Instant silence = now.minus(SILENCE_WINDOW);
        return new DailyNumbers(now,
                read("users", () -> new DailyNumbers.Users(repository.newUsersByRole(day, now),
                        repository.userActivity(silence, now))),
                read("bookings", () -> new DailyNumbers.Bookings(repository.newBookingsBySource(day, now),
                        repository.bookingActivity("APP", silence, now),
                        repository.bookingActivity("LINK", silence, now))),
                read("push", () -> new DailyNumbers.Push(repository.newPushPhones(day, now),
                        repository.pushActivity(silence, now))),
                read("codes", () -> repository.codeNumbers(now.minus(OtpFunnelMonitor.CODE_WINDOW),
                        now.minus(OtpFunnelMonitor.FRESH_CODE))),
                read("app-check", this::appCheck),
                read("outbox", () -> repository.givenUpMessages(day, now)),
                read("jobs", heartbeats::read),
                read("alarms", () -> watchState.tallies(ExternalCallSentryThrottle.ALARM_ROW_PREFIX)));
    }

    private DailyNumbers.AppCheck appCheck() {
        AppCheckMode mode = appCheck.getMode();
        if (mode == AppCheckMode.OFF) {
            return new DailyNumbers.AppCheck(mode, false, null);
        }
        return new DailyNumbers.AppCheck(mode, proofs.isProven(), watchState.tallies(RefusalAlarm.NAME_PREFIX));
    }

    private static <T> T read(String line, Supplier<T> query) {
        try {
            return query.get();
        } catch (RuntimeException e) {
            log.warn("daily numbers line not read line={} error={}", line, e.getClass().getSimpleName());
            return null;
        }
    }
}
