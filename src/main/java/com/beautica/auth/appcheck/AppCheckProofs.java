package com.beautica.auth.appcheck;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.RefusalAlarm;
import com.beautica.common.observability.WatchState;
import com.beautica.config.appcheck.AppCheckLogOnlyAlarm;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.config.appcheck.AppCheckProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * Phase 793 — has App Check ever worked in this environment? Until one good token was accepted (the proof row of 786,
 * of any app id), {@code ENFORCE} lets requests through. The switch is one way: nothing reopens it.
 *
 * <ul>
 *   <li>Read once before requests are taken, then every minute while nothing is proven; a good token switches this
 *       instance at once. A failed read counts as proven and is repeated a minute later.</li>
 *   <li>A proof taken from a token is remembered until its row is seen or written (D23): the job repeats a lost write
 *       on its own thread.</li>
 *   <li>A good token without {@code jti} is no proof; the row {@code app-check-no-jti} puts it into the alarms.</li>
 *   <li>Alarms (service {@code app-check}): {@code not_proven} (ENFORCE) and {@code log_only} (prod) every 6 h,
 *       {@code open_volume} above 100 requests let through in one 24 h count, {@code bad_app_id} at start in
 *       LOG_ONLY.</li>
 * </ul>
 * Alarm lines carry ages, counts and app ids cut to platform plus the last 6 characters only.
 */
@Component
public class AppCheckProofs {

    static final String OPEN_ROW = "app-check-open";
    static final String NO_JTI_ROW = "app-check-no-jti";
    static final String ALARM_ROW_PREFIX = "app-check-alarm:";
    /** D7: more than 100. */
    static final int OPEN_LIMIT = 101;
    static final Duration OPEN_WINDOW = Duration.ofHours(24);
    static final Duration ALARM_COOLDOWN = Duration.ofHours(6);
    private static final int APP_ID_TAIL = 6;

    private static final Logger log = LoggerFactory.getLogger(AppCheckProofs.class);

    private enum Proof {
        PROVEN("yes"), NOT_PROVEN("no"), UNREADABLE("not readable");

        private final String label;

        Proof(String label) {
            this.label = label;
        }
    }

    /** A proof this instance took from a token and has not yet seen or written in the table. */
    private record Unconfirmed(String appId, Instant at) {
    }

    /** Unreadable until the first read: blocks. */
    private final AtomicReference<Proof> proof = new AtomicReference<>(Proof.UNREADABLE);
    private final AtomicReference<Unconfirmed> unconfirmed = new AtomicReference<>();
    private final AppCheckProperties properties;
    private final WatchState watchState;
    private final Clock clock;
    private final ObjectProvider<AppCheckLogOnlyAlarm> logOnlyAlarm;

    public AppCheckProofs(AppCheckProperties properties, WatchState watchState, Clock clock,
                          ObjectProvider<AppCheckLogOnlyAlarm> logOnlyAlarm) {
        this.properties = properties;
        this.watchState = watchState;
        this.clock = clock;
        this.logOnlyAlarm = logOnlyAlarm;
    }

    /** D11: before the web server takes requests. */
    @PostConstruct
    void readAtStart() {
        AppCheckMode mode = properties.getMode();
        if (mode == AppCheckMode.OFF) {
            return;
        }
        read();
        log.info("app-check start mode={} proven={}", mode, proof.get().label);
    }

    /** D13 / D22: only after start-up, when Sentry is up. ENFORCE never gets here with a bad setting. */
    @EventListener(ApplicationReadyEvent.class)
    public void reportMalformedAppIds() {
        if (properties.getMode() != AppCheckMode.LOG_ONLY) {
            return;
        }
        String problem = settingsProblem();
        if (!problem.isEmpty()) {
            ExternalCallFailure.of("app-check", "proof").reason("bad_app_id").detail(problem).log(log);
        }
    }

    /** Empty when the project number and the app ids are usable. */
    private String settingsProblem() {
        boolean noIds = properties.allowedAppIds().isEmpty();
        if (!properties.hasUsableProjectNumber()) {
            return noIds ? "project_number=bad ids=none" : "project_number=bad";
        }
        if (noIds) {
            return "ids=none";
        }
        List<String> malformed = properties.malformedAppIds();
        return malformed.isEmpty() ? "" : "ids=" + shortIds(malformed);
    }

    /** @return whether refusals block; also true while the proof cannot be read */
    public boolean isProven() {
        return proof.get() != Proof.NOT_PROVEN;
    }

    /** A good, unused token of {@code appId} was accepted by this instance. */
    void prove(String appId) {
        if (proof.getAndSet(Proof.PROVEN) != Proof.PROVEN) {
            unconfirmed.set(new Unconfirmed(appId, clock.instant()));
        }
    }

    /** D19: a good token without {@code jti} was seen; returns at once. */
    void sawNoJti() {
        Instant at = clock.instant();
        watchState.submit(() -> watchState.countOk(NO_JTI_ROW, at));
    }

    /** One request let through without a good token while the check is open; returns at once. */
    public void letThrough() {
        Instant at = clock.instant();
        watchState.submit(() -> countLetThrough(at));
    }

    /** D11 / D17: the minute job. It keeps running after the proof; only the reading stops. */
    @Scheduled(fixedRateString = "${app.auth.app-check.proof-job.interval-ms:60000}",
            initialDelayString = "${app.auth.app-check.proof-job.initial-delay-ms:0}")
    public void tick() {
        AppCheckMode mode = properties.getMode();
        if (mode == AppCheckMode.OFF) {
            return;
        }
        confirmProof();
        if (proof.get() != Proof.PROVEN) {
            read();
        }
        Instant at = clock.instant();
        if (mode == AppCheckMode.ENFORCE) {
            if (proof.get() == Proof.NOT_PROVEN && claim("not_proven", at)) {
                raise("not_proven", describe(at));
            }
            return;
        }
        logOnlyAlarm.ifAvailable(alarm -> {
            if (claim("log_only", at)) {
                alarm.raise(describe(at));
            }
        });
    }

    private void read() {
        try {
            Proof seen = watchState.rows(RefusalAlarm.PROOF_PREFIX).isEmpty() ? Proof.NOT_PROVEN : Proof.PROVEN;
            proof.updateAndGet(current -> current == Proof.PROVEN ? current : seen);
        } catch (RuntimeException e) {
            proof.updateAndGet(current -> current == Proof.PROVEN ? current : Proof.UNREADABLE);
            log.warn("app-check proof not readable, blocking as proven error={}", e.getClass().getSimpleName());
        }
    }

    /** D23: a proof row exists, or is written now, not through the watch queue. */
    private void confirmProof() {
        Unconfirmed taken = unconfirmed.get();
        if (taken == null) {
            return;
        }
        try {
            if (watchState.rows(RefusalAlarm.PROOF_PREFIX).isEmpty()) {
                watchState.countOk(RefusalAlarm.PROOF_PREFIX + taken.appId(), taken.at());
            }
            unconfirmed.compareAndSet(taken, null);
        } catch (RuntimeException e) {
            log.warn("app-check proof not stored, repeating error={}", e.getClass().getSimpleName());
        }
    }

    private void countLetThrough(Instant at) {
        if (watchState.countRefused(OPEN_ROW, at, OPEN_WINDOW) >= OPEN_LIMIT
                && watchState.claimAlert(OPEN_ROW, OPEN_ROW, OPEN_LIMIT, at, ALARM_COOLDOWN).isPresent()) {
            raise("open_volume", describe(at));
        }
    }

    private boolean claim(String reason, Instant at) {
        try {
            return watchState.claimAlert(ALARM_ROW_PREFIX + reason, at, ALARM_COOLDOWN);
        } catch (RuntimeException e) {
            log.warn("app-check alarm claim failed reason={} error={}", reason, e.getClass().getSimpleName());
            return false;
        }
    }

    private void raise(String reason, String detail) {
        ExternalCallFailure.of("app-check", "proof").reason(reason).detail(detail).log(log);
    }

    /** D6 / D16. The claim is already taken, so a failed read still sends the alarm. */
    private String describe(Instant at) {
        try {
            List<WatchState.Row> proofs = watchState.rows(RefusalAlarm.PROOF_PREFIX);
            Instant lastOk = proofs.stream().map(WatchState.Row::lastOkAt)
                    .filter(java.util.Objects::nonNull).max(Instant::compareTo).orElse(null);
            String passed = watchState.row(OPEN_ROW)
                    .map(open -> "passed=" + open.streak() + " first=" + age(open.streakStartedAt(), at)
                            + " last=" + age(open.lastRefusedAt(), at))
                    .orElse("passed=0");
            Set<String> proven = proofs.stream()
                    .map(row -> row.name().substring(RefusalAlarm.PROOF_PREFIX.length()))
                    .collect(Collectors.toSet());
            List<String> missing = properties.allowedAppIds().stream().filter(id -> !proven.contains(id)).toList();
            String noJti = watchState.row(NO_JTI_ROW)
                    .map(row -> " no_jti=" + age(row.lastOkAt(), at))
                    .orElse("");
            return "last_ok=" + age(lastOk, at) + " " + passed
                    + " missing=" + (missing.isEmpty() ? ExternalCallFailure.NONE : shortIds(missing)) + noJti;
        } catch (RuntimeException e) {
            return "detail not readable error=" + e.getClass().getSimpleName();
        }
    }

    /** Platform plus the last {@value #APP_ID_TAIL} characters: {@code PiiRedactor} masks a whole id. */
    private static String shortIds(List<String> appIds) {
        return appIds.stream().map(AppCheckProofs::shortId).collect(Collectors.joining(","));
    }

    private static String shortId(String appId) {
        String[] parts = appId.split(":");
        String platform = parts.length > 2 && ("android".equals(parts[2]) || "ios".equals(parts[2])) ? parts[2] : "?";
        return platform + ":" + appId.substring(Math.max(0, appId.length() - APP_ID_TAIL));
    }

    private static String age(Instant then, Instant now) {
        return then == null ? "never" : Duration.between(then, now).toMinutes() + "min";
    }
}
