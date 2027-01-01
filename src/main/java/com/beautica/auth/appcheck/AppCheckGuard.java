package com.beautica.auth.appcheck;

import com.beautica.common.exception.IdentityException;
import com.beautica.common.observability.RefusalAlarm;
import com.beautica.common.web.RequestIdFilter;
import com.beautica.config.ClientVersionProperties;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.config.appcheck.AppCheckProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * B514 (AUTH-54, D5) — the ONE App Check gate for every endpoint that sends an SMS to a registered user or an
 * invitee; all logs and metrics live here. Reused by B516 (phone OTP send, forgot / change password SMS branch) and
 * B520 (staff invite create).
 *
 * <ul>
 *   <li>{@code OFF} — no-op, nothing counted.</li>
 *   <li>{@code LOG_ONLY} — verify, count, WARN on anything but valid, always pass.</li>
 *   <li>{@code ENFORCE} — missing / invalid → 403 {@code APP_CHECK_FAILED}; keys unavailable → 503
 *       {@code APP_CHECK_UNAVAILABLE}.</li>
 * </ul>
 * Counter {@value #METRIC}{@code {result, endpoint, mode}}; {@code endpoint} is the matched route pattern (bounded
 * cardinality), so the counters are cached per tag triple instead of rebuilt per request. Logs name the reason and endpoint only — never the token, never the phone.
 *
 * <p>Phone-first hardening (AUTH-D27 d) — a VALID token's {@code jti} is remembered until its {@code exp}
 * ({@link AppCheckReplayStore}) in every reuse mode; a second use is judged by its own mode
 * {@code app.auth.app-check.replay-mode}: OFF ignore, LOG_ONLY count {@code result=replay} + WARN and pass, ENFORCE 403
 * {@code APP_CHECK_FAILED}. In replay ENFORCE a valid token without {@code jti} counts as invalid. The reuse check has
 * its own switch: once proven, replay ENFORCE answers 403 also while the main mode is LOG_ONLY (AUTH-54). Applies only
 * while the main mode is not OFF. Phase 793 D19: a first use is a proof in every reuse mode, a token without
 * {@code jti} never is.
 *
 * <p>Phase 793 — nothing is blocked until this environment has accepted one good token ({@link AppCheckProofs}): until
 * then every refusal below (the reuse check too) passes, and is counted as let through.
 *
 * <p>Phase 786 (D7) — every checked request also reports at most ONE decision to {@link RefusalAlarm}: accepted (a
 * proof only when the replay store saw the first use), refused (also in LOG_ONLY), or neither (a reused token let
 * through in replay LOG_ONLY).
 */
@Component
public class AppCheckGuard {

    public static final String HEADER = "X-Firebase-AppCheck";
    public static final String METRIC = "appcheck.verify";
    private static final String UNKNOWN_ENDPOINT = "unknown";
    /** D4: Play builds above LATEST that may already run on the Internal track. */
    private static final int BUILD_HEADROOM = 5;
    /** D4: the plausible range while no latest build is configured. */
    private static final int UNCONFIGURED_MIN_BUILD = 1;
    private static final int UNCONFIGURED_MAX_BUILD = 1000;

    private static final Logger log = LoggerFactory.getLogger(AppCheckGuard.class);

    private final AppCheckVerifier verifier;
    private final AppCheckProperties properties;
    private final MeterRegistry meterRegistry;
    private final AppCheckReplayStore replayStore;
    private final ConcurrentMap<CounterKey, Counter> counters = new ConcurrentHashMap<>();

    /** D19: what a good token is worth as a proof; the last field of the accepted line. */
    private enum ProofUse {
        YES("yes"), REUSED("reused"), NO_JTI("no_jti");

        private final String tag;

        ProofUse(String tag) {
            this.tag = tag;
        }
    }

    private record CounterKey(AppCheckVerifier.Result result, String endpoint, AppCheckMode mode) {
    }

    private final RefusalAlarm refusalAlarm;
    private final ClientVersionProperties.Android androidBuilds;
    private final AppCheckProofs proofs;

    public AppCheckGuard(AppCheckVerifier verifier, AppCheckProperties properties, MeterRegistry meterRegistry,
                         AppCheckReplayStore replayStore, RefusalAlarm refusalAlarm,
                         ClientVersionProperties clientVersion, AppCheckProofs proofs) {
        this.verifier = verifier;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.replayStore = replayStore;
        this.refusalAlarm = refusalAlarm;
        this.androidBuilds = clientVersion.android();
        this.proofs = proofs;
    }

    /**
     * @throws IdentityException 403 {@code APP_CHECK_FAILED} / 503 {@code APP_CHECK_UNAVAILABLE}, ENFORCE only
     */
    public void check(HttpServletRequest request) {
        AppCheckMode mode = properties.getMode();
        if (mode == AppCheckMode.OFF) {
            return;
        }
        String endpoint = endpointOf(request);
        AppCheckVerifier.Verification verification = verifier.verifyToken(request.getHeader(HEADER));
        AppCheckVerifier.Result result = verification.result();
        count(result, endpoint, mode);
        if (result == AppCheckVerifier.Result.VALID) {
            checkReplay(verification, endpoint, mode);
            return;
        }
        log.warn("app-check rejected reason={} endpoint={} mode={}", result.tag(), endpoint, mode);
        refused(result);
        if (mode == AppCheckMode.LOG_ONLY || !proofs.isProven()) {
            proofs.letThrough();
            return;
        }
        throw new IdentityException(result == AppCheckVerifier.Result.UNAVAILABLE
                ? IdentityException.Code.APP_CHECK_UNAVAILABLE
                : IdentityException.Code.APP_CHECK_FAILED);
    }

    /**
     * B516 (AUTH-54) — the guard for endpoints that send an SMS on ONE branch only (forgot-password by phone,
     * change-password by SMS): the service calls this right before choosing the SMS branch, so the controller needs
     * no servlet plumbing. Outside a request (no bound {@link HttpServletRequest}) the token counts as missing — fail
     * closed in ENFORCE.
     *
     * @throws IdentityException as {@link #check}
     */
    public void checkCurrentRequest() {
        if (properties.getMode() == AppCheckMode.OFF) {
            return;
        }
        HttpServletRequest request = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                ? attrs.getRequest()
                : null;
        if (request != null) {
            check(request);
            return;
        }
        AppCheckMode mode = properties.getMode();
        AppCheckVerifier.Result result = verifier.verify(null);
        count(result, UNKNOWN_ENDPOINT, mode);
        log.warn("app-check rejected reason={} endpoint={} mode={}", result.tag(), UNKNOWN_ENDPOINT, mode);
        refused(result);
        if (mode == AppCheckMode.ENFORCE && proofs.isProven()) {
            throw new IdentityException(IdentityException.Code.APP_CHECK_FAILED);
        }
        proofs.letThrough();
    }

    /** AUTH-D27 (d) — the replay rule for a VALID token, under {@code replay-mode}; the first use is recorded in all. */
    private void checkReplay(AppCheckVerifier.Verification verification, String endpoint, AppCheckMode mode) {
        AppCheckMode replayMode = properties.getReplayMode();
        String jti = verification.jti();
        if (jti == null || jti.isBlank()) {
            proofs.sawNoJti();
            if (replayMode != AppCheckMode.ENFORCE) {
                accepted(verification, endpoint, mode, ProofUse.NO_JTI);
                return;
            }
            count(AppCheckVerifier.Result.INVALID, endpoint, mode);
            log.warn("app-check rejected reason=missing-jti endpoint={} mode={}", endpoint, replayMode);
            refused(AppCheckVerifier.Result.INVALID);
            if (proofs.isProven()) {
                throw new IdentityException(IdentityException.Code.APP_CHECK_FAILED);
            }
            proofs.letThrough();
            return;
        }
        if (replayStore.markFirstUse(jti, verification.expiresAt())) {
            accepted(verification, endpoint, mode, ProofUse.YES);
            return;
        }
        if (replayMode == AppCheckMode.OFF) {
            accepted(verification, endpoint, mode, ProofUse.REUSED);
            return;
        }
        count(AppCheckVerifier.Result.REPLAY, endpoint, mode);
        log.warn("app-check rejected reason={} endpoint={} mode={}",
                AppCheckVerifier.Result.REPLAY.tag(), endpoint, replayMode);
        if (replayMode == AppCheckMode.ENFORCE) {
            refused(AppCheckVerifier.Result.REPLAY);
            if (proofs.isProven()) {
                throw new IdentityException(IdentityException.Code.APP_CHECK_FAILED);
            }
        }
        // 793 D7: a reused token counts only while the check is open (LOG_ONLY, or nothing proven).
        if (mode == AppCheckMode.LOG_ONLY || !proofs.isProven()) {
            proofs.letThrough();
        }
    }

    /** D8: a good token leaves a trace; only a first use makes it a proof for its app id. */
    private void accepted(AppCheckVerifier.Verification verification, String endpoint, AppCheckMode mode,
                          ProofUse proofUse) {
        String build = currentBuild();
        log.info("app-check accepted endpoint={} build={} mode={} proof={}", endpoint, build, mode, proofUse.tag);
        boolean proves = proofUse == ProofUse.YES;
        refusalAlarm.accepted(build, proves ? verification.appId() : null);
        if (proves) {
            proofs.prove(verification.appId());
        }
    }

    private void refused(AppCheckVerifier.Result result) {
        refusalAlarm.refused(currentBuild(), result.tag());
    }

    /** D4: the build number of {@code X-App-Version} when plausible, else {@value RefusalAlarm#OTHER_BUILD}. */
    private String currentBuild() {
        String version = MDC.get(RequestIdFilter.APP_VERSION_MDC_KEY);
        int plus = version == null ? -1 : version.lastIndexOf('+');
        if (plus < 0) {
            return RefusalAlarm.OTHER_BUILD;
        }
        try {
            int build = Integer.parseInt(version.substring(plus + 1));
            return isPlausible(build) ? Integer.toString(build) : RefusalAlarm.OTHER_BUILD;
        } catch (NumberFormatException e) {
            return RefusalAlarm.OTHER_BUILD;
        }
    }

    private boolean isPlausible(int build) {
        int latest = androidBuilds.latestVersionCode();
        if (latest == 0) {
            return build >= UNCONFIGURED_MIN_BUILD && build <= UNCONFIGURED_MAX_BUILD;
        }
        return build >= androidBuilds.minVersionCode() && build <= (long) latest + BUILD_HEADROOM;
    }

    private void count(AppCheckVerifier.Result result, String endpoint, AppCheckMode mode) {
        counters.computeIfAbsent(new CounterKey(result, endpoint, mode), this::register).increment();
    }

    private Counter register(CounterKey key) {
        return Counter.builder(METRIC)
                .tag("result", key.result().tag())
                .tag("endpoint", key.endpoint())
                .tag("mode", key.mode().name())
                .register(meterRegistry);
    }

    private static String endpointOf(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern instanceof String route ? request.getMethod() + " " + route : UNKNOWN_ENDPOINT;
    }
}
