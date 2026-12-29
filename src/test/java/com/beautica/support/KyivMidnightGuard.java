package com.beautica.support;

import com.beautica.common.TimeZones;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;

/**
 * For tests that derive dates from the live Kyiv "today": if a test would start just BEFORE the Kyiv day ends, holds it
 * until just after midnight, so the date cannot roll over between the test's reading and the server's. Never skips.
 *
 * <p>An extension rather than a {@code @BeforeEach} so that the wait happens before every {@code @BeforeEach} seed
 * and is not charged to the {@link SlowTestExtension} budget.
 */
public class KyivMidnightGuard implements BeforeEachCallback {

    /** Covers one test method: at most 5 sequential HTTP calls at the client's 10 s timeout, plus its setup. */
    static final Duration WINDOW = Duration.ofSeconds(60);

    /** Lands strictly inside the new day even if the sleep's timer and the wall clock disagree slightly. */
    static final Duration PAST_MIDNIGHT = Duration.ofSeconds(1);

    /** How long a test starting at {@code now} must wait; {@link Duration#ZERO} means start at once. */
    static Duration waitBeforeStart(Instant now) {
        Instant nextMidnight = now.atZone(TimeZones.KYIV).toLocalDate().plusDays(1)
                .atStartOfDay(TimeZones.KYIV).toInstant();
        Duration left = Duration.between(now, nextMidnight);
        return left.compareTo(WINDOW) > 0 ? Duration.ZERO : left.plus(PAST_MIDNIGHT);
    }

    @Override
    public void beforeEach(ExtensionContext context) throws InterruptedException {
        Duration wait = waitBeforeStart(ZonedDateTime.now(TimeZones.KYIV).toInstant());
        if (wait.isZero()) {
            return;
        }
        Thread.sleep(wait);
        SlowTestExtension.restartClock(context);
    }
}
