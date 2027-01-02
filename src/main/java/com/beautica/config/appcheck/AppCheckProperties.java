package com.beautica.config.appcheck;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * B514 (AUTH-54, D5) — Firebase App Check on endpoints that send an SMS. Prefix {@code app.auth.app-check}.
 *
 * <ul>
 *   <li>{@code mode} ({@code APP_AUTH_APP_CHECK_MODE}) — {@link AppCheckMode}. Defaults: {@code application.yml}
 *       ENFORCE, staging LOG_ONLY, local and test OFF. Prod without staging refuses OFF at boot
 *       ({@code EnvironmentFingerprintGuard}, rule {@code prod-app-check-off}).</li>
 *   <li>{@code project-number} ({@code APP_AUTH_APP_CHECK_PROJECT_NUMBER}) — Firebase project number of
 *       {@code beautica-cb9fb}; the token's {@code iss} and {@code aud} are derived from it. Not a secret.</li>
 *   <li>{@code app-ids} ({@code APP_AUTH_APP_CHECK_APP_IDS}) — comma list of allowed Firebase app ids; the token's
 *       {@code sub} must be one of them.</li>
 *   <li>{@code replay-mode} ({@code APP_AUTH_APP_CHECK_REPLAY}) — phone-first hardening (AUTH-D27 d): what a token
 *       whose {@code jti} was already accepted gets — OFF ignore, LOG_ONLY count + WARN, ENFORCE 403
 *       {@code APP_CHECK_FAILED} (a token without {@code jti} is invalid in ENFORCE). Default LOG_ONLY everywhere;
 *       the boot guard refuses ENFORCE below the first limited-use build (AUTH-D29).</li>
 *   <li>{@code jwks-url} — Google's App Check JWKS; prod must use the default (fingerprint rule
 *       {@code prod-app-check-jwks-url}). ITs point it at a WireMock stub.</li>
 *   <li>{@code alarm.*} (phase 786) — when refusals raise a Sentry event: {@code threshold} (known build),
 *       {@code threshold-no-build}, {@code window} of one streak, {@code cooldown} between two alarms of one build.
 *       Each must be above zero, whatever the mode.</li>
 * </ul>
 *
 * <p>Boot validation ({@link #afterPropertiesSet}): ENFORCE needs a numeric project number and at least one app id,
 * each {@code 1:<project number>:android|ios:<hex, lower case>} of that project (phase 793 D13, D20), so a
 * half-configured environment fails at deploy. LOG_ONLY, the emergency lever, starts with any of these wrong (D22) and
 * {@code AppCheckProofs} raises the ERROR. A blank {@code jwks-url} stops the start in every mode but OFF.
 */
@ConfigurationProperties(prefix = "app.auth.app-check")
public class AppCheckProperties implements InitializingBean {

    public static final String GOOGLE_JWKS_URL = "https://firebaseappcheck.googleapis.com/v1/jwks";
    /** Token issuer prefix; the full issuer is this + the project number. */
    public static final String ISSUER_PREFIX = "https://firebaseappcheck.googleapis.com/";

    private static final Pattern PROJECT_NUMBER = Pattern.compile("[0-9]{1,20}");

    private AppCheckMode mode = AppCheckMode.ENFORCE;
    private AppCheckMode replayMode = AppCheckMode.LOG_ONLY;
    private String projectNumber;
    private List<String> appIds = List.of();
    private String jwksUrl = GOOGLE_JWKS_URL;
    private Duration jwksCacheTtl = Duration.ofHours(6);
    /** Floor between two JWKS fetches triggered by an unknown {@code kid} (a forged kid must not drive refetches). */
    private Duration jwksMinRefetchInterval = Duration.ofMinutes(1);
    private Duration connectTimeout = Duration.ofSeconds(2);
    private Duration readTimeout = Duration.ofSeconds(3);

    private final Alarm alarm = new Alarm();

    /** Phase 786 (D3, D5, D6) — limits of the refusal alarm. */
    public static class Alarm {
        private int threshold = 3;
        private int thresholdNoBuild = 30;
        private Duration window = Duration.ofHours(72);
        private Duration cooldown = Duration.ofHours(6);

        public int getThreshold() {
            return threshold;
        }

        public void setThreshold(int threshold) {
            this.threshold = threshold;
        }

        public int getThresholdNoBuild() {
            return thresholdNoBuild;
        }

        public void setThresholdNoBuild(int thresholdNoBuild) {
            this.thresholdNoBuild = thresholdNoBuild;
        }

        public Duration getWindow() {
            return window;
        }

        public void setWindow(Duration window) {
            this.window = window;
        }

        public Duration getCooldown() {
            return cooldown;
        }

        public void setCooldown(Duration cooldown) {
            this.cooldown = cooldown;
        }

        private void requirePositive() {
            requirePositive("threshold", threshold > 0);
            requirePositive("threshold-no-build", thresholdNoBuild > 0);
            requirePositive("window", window != null && window.isPositive());
            requirePositive("cooldown", cooldown != null && cooldown.isPositive());
        }

        private static void requirePositive(String key, boolean positive) {
            if (!positive) {
                throw new IllegalStateException("app.auth.app-check.alarm." + key + " must be above zero");
            }
        }
    }

    public Alarm getAlarm() {
        return alarm;
    }

    @Override
    public void afterPropertiesSet() {
        alarm.requirePositive();
        if (mode == null) {
            throw new IllegalStateException("app.auth.app-check.mode must be OFF, LOG_ONLY or ENFORCE");
        }
        if (replayMode == null) {
            throw new IllegalStateException("app.auth.app-check.replay-mode must be OFF, LOG_ONLY or ENFORCE");
        }
        if (mode == AppCheckMode.OFF) {
            return;
        }
        if (jwksUrl == null || jwksUrl.isBlank()) {
            throw new IllegalStateException("app.auth.app-check.jwks-url must be set when the mode is " + mode);
        }
        if (mode == AppCheckMode.ENFORCE) {
            requireUsableForEnforce();
        }
    }

    private void requireUsableForEnforce() {
        if (!hasUsableProjectNumber()) {
            throw new IllegalStateException("app.auth.app-check.project-number (APP_AUTH_APP_CHECK_PROJECT_NUMBER) "
                    + "must be the numeric Firebase project number when app.auth.app-check.mode is " + mode);
        }
        if (allowedAppIds().isEmpty()) {
            throw new IllegalStateException("app.auth.app-check.app-ids (APP_AUTH_APP_CHECK_APP_IDS) must list at "
                    + "least one Firebase app id when app.auth.app-check.mode is " + mode);
        }
        if (!malformedAppIds().isEmpty()) {
            throw new IllegalStateException("app.auth.app-check.app-ids (APP_AUTH_APP_CHECK_APP_IDS) has an entry "
                    + "that is not 1:<project number>:android|ios:<hex> of project " + projectNumber.strip());
        }
    }

    public boolean hasUsableProjectNumber() {
        return projectNumber != null && PROJECT_NUMBER.matcher(projectNumber.strip()).matches();
    }

    /** The allowed app ids that are not a Firebase app id of the configured project; needs a usable project number. */
    public List<String> malformedAppIds() {
        Pattern appId = Pattern.compile("1:" + Pattern.quote(projectNumber.strip()) + ":(android|ios):[0-9a-f]+");
        return allowedAppIds().stream().filter(id -> !appId.matcher(id).matches()).toList();
    }

    /** {@code https://firebaseappcheck.googleapis.com/<project-number>}. */
    public String expectedIssuer() {
        return ISSUER_PREFIX + projectNumber.strip();
    }

    /** {@code projects/<project-number>} — must be one of the token's audiences. */
    public String expectedAudience() {
        return "projects/" + projectNumber.strip();
    }

    /** The configured app ids, blank entries dropped and surrounding spaces stripped. */
    public List<String> allowedAppIds() {
        return appIds.stream().filter(id -> id != null && !id.isBlank()).map(String::strip).toList();
    }

    public AppCheckMode getMode() {
        return mode;
    }

    public void setMode(AppCheckMode mode) {
        this.mode = mode;
    }

    public AppCheckMode getReplayMode() {
        return replayMode;
    }

    public void setReplayMode(AppCheckMode replayMode) {
        this.replayMode = replayMode;
    }

    public String getProjectNumber() {
        return projectNumber;
    }

    public void setProjectNumber(String projectNumber) {
        this.projectNumber = projectNumber;
    }

    public List<String> getAppIds() {
        return appIds;
    }

    public void setAppIds(List<String> appIds) {
        this.appIds = appIds == null ? List.of() : List.copyOf(appIds);
    }

    public String getJwksUrl() {
        return jwksUrl;
    }

    public void setJwksUrl(String jwksUrl) {
        this.jwksUrl = jwksUrl;
    }

    public Duration getJwksCacheTtl() {
        return jwksCacheTtl;
    }

    public void setJwksCacheTtl(Duration jwksCacheTtl) {
        this.jwksCacheTtl = jwksCacheTtl;
    }

    public Duration getJwksMinRefetchInterval() {
        return jwksMinRefetchInterval;
    }

    public void setJwksMinRefetchInterval(Duration jwksMinRefetchInterval) {
        this.jwksMinRefetchInterval = jwksMinRefetchInterval;
    }

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    public Duration getReadTimeout() {
        return readTimeout;
    }

    public void setReadTimeout(Duration readTimeout) {
        this.readTimeout = readTimeout;
    }
}
