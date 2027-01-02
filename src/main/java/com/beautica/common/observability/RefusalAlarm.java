package com.beautica.common.observability;

import com.beautica.config.appcheck.AppCheckProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Phase 786 (D3–D6, REL-37) — "nothing passed since N refusals" for App Check, one streak per app build. At the limit
 * the ERROR line of {@link ExternalCallFailure} (service {@code app-check}) is logged, then at most once per cooldown
 * and build. The line carries the build, the last result, the count and the ages of the last good token only.
 * Both methods return at once; the counting happens on the {@link WatchState} thread.
 */
@Component
public class RefusalAlarm {

    /** The build of a request whose app version is absent or implausible. */
    public static final String OTHER_BUILD = "other";
    public static final String NAME_PREFIX = "app-check:";
    public static final String PROOF_PREFIX = "app-check-proof:";

    private static final Logger log = LoggerFactory.getLogger(RefusalAlarm.class);

    private final WatchState watchState;
    private final AppCheckProperties.Alarm limits;
    private final Clock clock;

    public RefusalAlarm(WatchState watchState, AppCheckProperties properties, Clock clock) {
        this.watchState = watchState;
        this.limits = properties.getAlarm();
        this.clock = clock;
    }

    /** @param provenAppId the Firebase app id when the token's first use was seen, else {@code null} */
    public void accepted(String build, String provenAppId) {
        Instant at = clock.instant();
        watchState.submit(() -> {
            // 793 D23: the proof first, so a failing build count cannot lose it.
            if (provenAppId != null) {
                watchState.countOk(PROOF_PREFIX + provenAppId, at);
            }
            watchState.countOk(NAME_PREFIX + build, at);
        });
    }

    public void refused(String build, String result) {
        Instant at = clock.instant();
        watchState.submit(() -> countRefusal(build, result, at));
    }

    private void countRefusal(String build, String result, Instant at) {
        boolean noBuild = OTHER_BUILD.equals(build);
        int limit = noBuild ? limits.getThresholdNoBuild() : limits.getThreshold();
        String name = NAME_PREFIX + build;
        if (watchState.countRefused(name, at, limits.getWindow()) < limit) {
            return;
        }
        watchState.claimAlert(name, NAME_PREFIX, limit, at, limits.getCooldown())
                .ifPresent(alert -> ExternalCallFailure.of("app-check", "verify")
                        .reason(noBuild ? "all_refused_no_build" : "all_refused")
                        .detail("build=" + build + " result=" + result + " streak=" + alert.streak()
                                + " last_ok=" + age(alert.lastOkAt(), at)
                                + " last_ok_any=" + age(alert.familyLastOkAt(), at))
                        .log(log));
    }

    private static String age(Instant then, Instant now) {
        return then == null ? "never" : Duration.between(then, now).toMinutes() + "min";
    }
}
