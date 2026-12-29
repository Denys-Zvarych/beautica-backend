package com.beautica.config;

import com.beautica.config.appcheck.AppCheckLogOnlyAlarm;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.config.appcheck.AppCheckProperties;
import com.beautica.notification.mail.MailTransportKind;
import com.beautica.review.invite.config.ReviewInviteProperties;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Refuses to boot a container whose independent environment signals disagree (Phase 368, D2).
 *
 * <p><b>When it runs.</b> As an {@link EnvironmentPostProcessor} ordered last, i.e. after config data
 * (profiles, {@code application-*.yml}) is loaded and before the application context, the web server or
 * any {@code @Scheduled}/outbox job exists. A mis-wired container therefore never serves a request or
 * sends a message before it fails. The DB-side check ({@link DeploymentEnvironmentStamp}) needs a
 * datasource and runs during singleton initialisation, still before the web server starts. The startup
 * banner is a separate runner ({@link EnvironmentBannerRunner}).
 *
 * <p><b>Signals that must agree</b> for {@code staging} / {@code prod}: the active Spring profiles, the
 * resolved {@code beautica.environment} (relaxed binding, so {@code BEAUTICA_ENVIRONMENT=local} cannot
 * hide a {@code prod}/{@code staging} profile), the Railway-injected {@code RAILWAY_ENVIRONMENT_NAME},
 * and the resource names (exact R2 bucket, mail host allowlist, SMS mode, provider credentials). The
 * guard is skipped only for a genuinely local container: environment {@code LOCAL}, no
 * {@code prod}/{@code staging} profile and no Railway variable.
 *
 * <p><b>Messages name the rule and the property, never a value</b>: several of these properties are
 * secrets, and the rest (hostnames, bucket) are one hop from them.
 *
 * <p><b>Operator duty (Phase 369):</b> this guard cannot see secrets it must not read — staging and prod
 * must be provisioned with <em>different</em> {@code JWT_SECRET} and {@code OUTBOX_PAYLOAD_KEY} values,
 * so a token or outbox row from one environment is worthless in the other.
 */
public class EnvironmentFingerprintGuard implements EnvironmentPostProcessor, Ordered {

    static final String RAILWAY_ENV_VAR = "RAILWAY_ENVIRONMENT_NAME";
    static final String STAGING_BUCKET = "beautica-media-staging";
    static final String PROD_BUCKET = "beautica-media-prod";
    static final String STAGING_PRIVATE_BUCKET = "beautica-notes-staging";
    static final String PROD_PRIVATE_BUCKET = "beautica-notes-prod";
    /**
     * Phase 432 D1: the prod Telegram bot ({@code @beautica_app_bot}), pinned in code so an env edit cannot lift the
     * staging refusal. Not a secret — {@code getMe} exposes it; a token is {@code <botId>:<secret>}.
     */
    static final long PROD_TELEGRAM_BOT_ID = 9132001358L;
    static final String PROD_TELEGRAM_BOT_USERNAME = "beautica_app_bot";
    static final String DEV_INTERNAL_API_KEY = "changeme-dev-only";
    static final int MIN_INTERNAL_API_KEY_LENGTH = 32;
    static final String SENTRY_EU_HOST_SUFFIX = ".de.sentry.io";

    private static final java.util.regex.Pattern EMAIL_SHAPE =
            java.util.regex.Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[a-z]{2,}$", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final List<String> RESERVED_TEST_TLDS = List.of(".test", ".example", ".localhost", ".invalid", ".local", ".internal", ".home.arpa");

    private static final List<String> RESERVED_EXAMPLE_DOMAINS = List.of("example.com", "example.net", "example.org");

    private static final Pattern NAME_SEPARATORS = Pattern.compile("[-_.]");
    private static final Profiles PROD = Profiles.of("prod");
    private static final Profiles STAGING = Profiles.of("staging");
    private static final Profiles TEST = Profiles.of("test");
    private static final Profiles LOCAL = Profiles.of("local");
    static final String GUEST_PII_RETENTION_ENABLED = "app.guest-pii-retention.enabled";

    /** Placeholder an operator sets for {@code BREVO_SMTP_LOGIN}/{@code BREVO_SMTP_KEY} until Brevo exists (Phase 367 D9). */
    static final String BREVO_PENDING = "PENDING";

    /** Effective Brevo HTTPS API key (Phase 374); the yml resolves it from {@code BREVO_API_KEY}. */
    static final String BREVO_API_KEY_PROPERTY = "app.mail.brevo-api.api-key";
    static final String BREVO_API_BASE_URL_PROPERTY = "app.mail.brevo-api.base-url";
    static final String BREVO_API_ORIGIN = "https://api.brevo.com";
    static final String LOGO_URL_PROPERTY = "app.mail.logo-url";
    /** Prod e-mail logo must be served from our own site (same domain as the sender). */
    static final String PROD_LOGO_URL_PREFIX = "https://beautica.app/";

    /** Conservative floor for {@code TURBOSMS_TOKEN}; the provider documents no length (see {@link #isPlaceholderSecret}). */
    static final int MIN_SMS_TOKEN_LENGTH = 16;
    /**
     * Floor for {@code SMSCLUB_TOKEN}. Real SMSClub API tokens are 15 characters, mixed-case alphanumeric
     * (observed 2026-11-07), so the shared {@link #MIN_SMS_TOKEN_LENGTH} of 16 rejected a real token and
     * crashed prod boot; 12 still rejects short placeholder words.
     */
    static final int MIN_SMSCLUB_TOKEN_LENGTH = 12;
    private static final List<String> SECRET_PLACEHOLDERS = List.of("pending", "changeme", "todo", "xxx", "tbd");

    private final Log log;

    /**
     * The ONLY public constructor, so Spring Boot's factory loader can only choose the
     * {@link DeferredLogFactory} path: warnings are buffered until the logging system is initialised.
     * (A second public no-arg constructor made the choice ambiguous and could silently log to a
     * not-yet-configured system.) Tests use the package-private {@link #verify(Environment, Log)}.
     */
    public EnvironmentFingerprintGuard(DeferredLogFactory logFactory) {
        this.log = logFactory.getLog(EnvironmentFingerprintGuard.class);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        verify(environment, log);
    }

    /** Last, so config data (and the DB-URL normaliser registered before it) has already run. */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    /**
     * @throws IllegalStateException when any rule is violated; the message lists every violated rule
     */
    public static void verify(Environment env) {
        verify(env, LogFactory.getLog(EnvironmentFingerprintGuard.class));
    }

    static void verify(Environment env, Log log) {
        verify(env, log, Runtime.version().feature());
    }

    /** As {@link #verify(Environment, Log)} with the Java feature version as a parameter, so tests can set it. */
    static void verify(Environment env, Log log, int javaFeature) {
        DeployEnvironment environment = environmentOf(env);
        boolean prodProfile = env.acceptsProfiles(PROD);
        boolean stagingProfile = env.acceptsProfiles(STAGING);
        boolean onRailway = !isBlank(env.getProperty(RAILWAY_ENV_VAR));
        List<String> violations = new ArrayList<>();
        // Sentry rules run for every environment, including a genuinely local one (Phase 371, D6).
        checkSentry(env, environment, violations);
        if (environment == DeployEnvironment.LOCAL && !prodProfile && !stagingProfile && !onRailway) {
            failOnViolations(environment, violations);
            return;
        }
        checkProfiles(environment, prodProfile, stagingProfile, violations);
        checkLocalProfile(env, prodProfile, stagingProfile, onRailway, violations);
        checkRailwayName(env, environment, violations);
        if (environment != DeployEnvironment.LOCAL) {
            checkVirtualThreads(env, javaFeature, violations);
            checkAuthLimits(env, violations);
            checkClientIpTrust(env, violations);
            checkPhoneFirstRollout(env, log, violations);
            checkAppleEmailAdoption(env, ClientBuildFloors.PROVIDER_EMAIL_MIN_VERSION_CODE,
                    ClientBuildFloors.PROVIDER_EMAIL_MIN_IOS_BUILD_NUMBER, log, violations);
            checkR2Bucket(env, environment, violations);
            checkLinkBaseUrls(env, environment, violations);
            checkInternalApiKey(env, violations);
            checkInternalCatalogKey(env, violations);
            checkRetentionJobs(env, environment, violations);
            if (environment == DeployEnvironment.PROD) {
                checkProd(env, violations);
                alertAppCheckLogOnly(env, log);
                if (brevoApiTransport(env)) {
                    checkBrevoApi(env, violations);
                } else {
                    // Phase 374: SMTP cannot leave Railway, so prod on smtp is a violation; the legacy WARN still
                    // prints so an operator sees both facts in one boot log.
                    violations.add("rule prod-mail-transport: app.mail.transport must be brevo-api in prod");
                    warnBrevoUnconfigured(env, log);
                }
            } else {
                checkStaging(env, violations);
            }
        }
        failOnViolations(environment, violations);
    }

    private static void failOnViolations(DeployEnvironment environment, List<String> violations) {
        if (!violations.isEmpty()) {
            throw new IllegalStateException("Environment fingerprint mismatch (beautica.environment="
                    + environment.token() + "): " + String.join("; ", violations));
        }
    }

    /**
     * Phase 371 (D6). Messages name the rule and property only — never the DSN (it carries the client key).
     * <ul>
     *   <li>{@code sentry-local}: LOCAL (incl. test) may enable Sentry only with a loopback DSN (WireMock ITs).</li>
     *   <li>{@code sentry-region}: a staging/prod DSN must point at the EU ingest ({@value #SENTRY_EU_HOST_SUFFIX}).</li>
     *   <li>{@code sentry-debug} / {@code sentry-send-default-pii}: outside LOCAL both must be unset or false
     *       ({@code SENTRY_DEBUG=true} prints the DSN; default PII would attach IPs and user data).</li>
     *   <li>{@code sentry-data-collection}: outside LOCAL no {@code sentry.data-collection.*} property may be set.</li>
     *   <li>{@code sentry-environment}: when enabled, {@code sentry.environment} must equal the lower-case
     *       {@code beautica.environment} token (blocks a stray {@code SENTRY_ENVIRONMENT}).</li>
     *   <li>{@code sentry-dsn-required} (Phase 367 D5): a blank DSN is a violation in PROD only.</li>
     * </ul>
     * A blank DSN is allowed in LOCAL and STAGING (SDK disabled, banner {@code sentry=off}).
     */
    private static void checkSentry(Environment env, DeployEnvironment environment, List<String> violations) {
        boolean enabled = sentryEnabledFlag(env);
        String dsn = readOrNull(env, "sentry.dsn");
        if (isBlank(dsn)) {
            if (environment == DeployEnvironment.PROD) {
                violations.add("rule sentry-dsn-required: sentry.dsn (SENTRY_DSN) must be set in prod");
            }
        } else {
            String host = dsnHost(dsn);
            if (environment == DeployEnvironment.LOCAL) {
                if (enabled && (host == null || !isLoopback(host))) {
                    violations.add("rule sentry-local: sentry.enabled must be false in local unless sentry.dsn is loopback");
                }
            } else if (host == null || !host.endsWith(SENTRY_EU_HOST_SUFFIX)) {
                violations.add("rule sentry-region: sentry.dsn host must end with " + SENTRY_EU_HOST_SUFFIX
                        + " in " + environment.token());
            }
        }
        if (environment != DeployEnvironment.LOCAL) {
            // SENTRY_DEBUG=true makes the SDK print its options, DSN included, to stdout.
            if (!isUnsetOrFalse(readOrNull(env, "sentry.debug"))) {
                violations.add("rule sentry-debug: sentry.debug must be false in " + environment.token());
            }
            if (!isUnsetOrFalse(readOrNull(env, "sentry.send-default-pii"))) {
                violations.add("rule sentry-send-default-pii: sentry.send-default-pii must be false in "
                        + environment.token());
            }
            // Sentry's finer switches for the same data (phase 709): none of them may be set, not even to false.
            if (hasSentryDataCollection(env)) {
                violations.add("rule sentry-data-collection: sentry.data-collection.* must not be set in "
                        + environment.token());
            }
        }
        if (enabled && !environment.token().equals(readOrNull(env, "sentry.environment"))) {
            violations.add("rule sentry-environment: sentry.environment must equal beautica.environment");
        }
    }

    /**
     * Phase 409 audit-fix cycle 1 — the timers behind privacy-policy retention promises cannot be switched off
     * outside LOCAL: {@code app.guest-pii-retention.enabled=false} would stop guest anonymisation, the D1 link step and
     * the D2 blocked-link purge; an active {@code test} profile would drop {@code TelegramLinkTokenPurgeJob}
     * ({@code @Profile("!test")}, the 2-day code purge and the orphan backstop). Unset = enabled (matchIfMissing).
     */
    private static void checkRetentionJobs(Environment env, DeployEnvironment environment, List<String> violations) {
        String retention = readOrNull(env, GUEST_PII_RETENTION_ENABLED);
        if (!isBlank(retention) && !"true".equalsIgnoreCase(retention.strip())) {
            violations.add("rule retention-jobs-enabled: " + GUEST_PII_RETENTION_ENABLED + " must be true in "
                    + environment.token());
        }
        if (env.acceptsProfiles(TEST)) {
            violations.add("rule retention-jobs-enabled: the test profile must not be active in " + environment.token()
                    + " (it disables TelegramLinkTokenPurgeJob)");
        }
    }

    /** Unset = the SDK default (false). Anything but a literal false (true, garbage) fails closed. */
    private static boolean isUnsetOrFalse(String raw) {
        return isBlank(raw) || "false".equalsIgnoreCase(raw.strip());
    }

    /**
     * A prefix can only be found by listing names. Case, {@code -}, {@code _} and {@code .} are ignored, so every
     * spelling relaxed binding accepts is covered, {@code SENTRY_DATA_COLLECTION_*} included.
     */
    private static boolean hasSentryDataCollection(Environment env) {
        return env instanceof ConfigurableEnvironment configurable && configurable.getPropertySources().stream()
                .filter(EnumerablePropertySource.class::isInstance)
                .flatMap(source -> Arrays.stream(((EnumerablePropertySource<?>) source).getPropertyNames()))
                .anyMatch(name -> NAME_SEPARATORS.matcher(name).replaceAll("").toLowerCase(Locale.ROOT)
                        .startsWith("sentrydatacollection"));
    }

    private static boolean sentryEnabledFlag(Environment env) {
        String raw = readOrNull(env, "sentry.enabled");
        return raw != null && Boolean.parseBoolean(raw.strip());
    }

    /** @return the normalised DSN host, or {@code null} when the DSN does not parse or has no host */
    private static String dsnHost(String dsn) {
        try {
            String host = new URI(dsn.strip()).getHost();
            return host == null || host.isBlank() ? null : normaliseHost(host);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /** {@code on} only when Sentry is enabled and a DSN is set — the SDK is a no-op otherwise. Never the DSN. */
    static String sentryState(Environment env) {
        return sentryEnabledFlag(env) && !isBlank(readOrNull(env, "sentry.dsn")) ? "on" : "off";
    }

    static DeployEnvironment environmentOf(Environment env) {
        return Binder.get(env).bind("beautica.environment", DeployEnvironment.class).orElse(DeployEnvironment.LOCAL);
    }

    static SmsMode smsModeOf(Environment env) {
        return Binder.get(env).bind("beautica.sms.mode", SmsMode.class).orElse(SmsMode.TURBOSMS);
    }

    private static void checkProfiles(DeployEnvironment environment, boolean prodProfile, boolean stagingProfile,
                                      List<String> violations) {
        if ((prodProfile || stagingProfile) && environment == DeployEnvironment.LOCAL) {
            violations.add("rule profile-environment: prod/staging profile active but beautica.environment is local");
        } else if (stagingProfile && environment != DeployEnvironment.STAGING) {
            violations.add("rule profile-environment: staging profile active but beautica.environment is not staging");
        } else if (prodProfile && !stagingProfile && environment != DeployEnvironment.PROD) {
            violations.add("rule profile-environment: prod profile active but beautica.environment is not prod");
        }
    }

    /**
     * The {@code local} profile relaxes auth limits and rate limits for manual phone testing
     * ({@code application-local.yml}), so it must never ride along with a prod/staging profile or run on Railway.
     * Reached only when the guard is not skipped, i.e. a prod/staging profile, a non-LOCAL environment or Railway.
     */
    private static void checkLocalProfile(Environment env, boolean prodProfile, boolean stagingProfile, boolean onRailway,
                                          List<String> violations) {
        if (env.acceptsProfiles(LOCAL) && (prodProfile || stagingProfile || onRailway)) {
            violations.add("rule local-profile: local profile must not be active with prod/staging or on Railway");
        }
    }

    /**
     * Outside LOCAL the {@code app.auth-limits.*} values may only tighten the {@link AuthLimitsProperties#defaults()}:
     * no count above its default, no {@code login-lock-window} below it. Bound exactly as the
     * {@code @ConfigurationProperties} bean binds it (unset = defaults); a value that cannot be bound fails closed
     * with this rule. Names the properties only, never a value or the bind error's message.
     */
    private static void checkAuthLimits(Environment env, List<String> violations) {
        AuthLimitsProperties limits;
        try {
            limits = Binder.get(env).bind(AUTH_LIMITS_PREFIX, AuthLimitsProperties.class)
                    .orElseGet(AuthLimitsProperties::defaults);
        } catch (org.springframework.boot.context.properties.bind.BindException e) {
            violations.add("rule auth-limits-not-loosened: " + AUTH_LIMITS_PREFIX + ".* could not be bound");
            return;
        }
        AuthLimitsProperties defaults = AuthLimitsProperties.defaults();
        List<String> loosened = new ArrayList<>();
        addIfAbove(loosened, "phone-otp-max-sends-per-window", limits.phoneOtpMaxSendsPerWindow(),
                defaults.phoneOtpMaxSendsPerWindow());
        addIfAbove(loosened, "phone-otp-max-verify-attempts", limits.phoneOtpMaxVerifyAttempts(),
                defaults.phoneOtpMaxVerifyAttempts());
        addIfAbove(loosened, "email-code-max-verify-attempts", limits.emailCodeMaxVerifyAttempts(),
                defaults.emailCodeMaxVerifyAttempts());
        addIfAbove(loosened, "login-max-failures", limits.loginMaxFailures(), defaults.loginMaxFailures());
        addIfAbove(loosened, "otp-verify-ip-capacity", limits.otpVerifyIpCapacity(), defaults.otpVerifyIpCapacity());
        addIfAbove(loosened, "guest-booking-ip-capacity", limits.guestBookingIpCapacity(),
                defaults.guestBookingIpCapacity());
        addIfAbove(loosened, "social-signin-ip-capacity", limits.socialSigninIpCapacity(),
                defaults.socialSigninIpCapacity());
        addIfAbove(loosened, "phone-failed-verifies-per-day", limits.phoneFailedVerifiesPerDay(),
                defaults.phoneFailedVerifiesPerDay());
        if (limits.otpResendCooldownSeconds() < defaults.otpResendCooldownSeconds()) {
            loosened.add(AUTH_LIMITS_PREFIX + ".otp-resend-cooldown-seconds");
        }
        if (limits.loginLockWindow().compareTo(defaults.loginLockWindow()) < 0) {
            loosened.add(AUTH_LIMITS_PREFIX + ".login-lock-window");
        }
        if (!loosened.isEmpty()) {
            violations.add("rule auth-limits-not-loosened: " + String.join(", ", loosened)
                    + " must not be looser than the AuthLimitsProperties defaults outside local");
        }
    }

    static final String CLIENT_IP_TRUST = "app.rate-limit.trust-forwarded-headers";

    /**
     * Phase 525 (D5, rule {@code client-ip-trust}): outside local the per-IP key must come from Railway's header —
     * with {@code false} every user would share the few hop addresses. Bound as {@link ClientIpProperties} binds it
     * (unset = true); a value that cannot be bound fails closed.
     */
    private static void checkClientIpTrust(Environment env, List<String> violations) {
        boolean trusted;
        try {
            trusted = Binder.get(env).bind(CLIENT_IP_TRUST, Boolean.class).orElse(true);
        } catch (org.springframework.boot.context.properties.bind.BindException e) {
            trusted = false;
        }
        if (!trusted) {
            violations.add("rule client-ip-trust: " + CLIENT_IP_TRUST + " must be true outside local");
        }
    }

    static final String AUTH_LIMITS_PREFIX = "app.auth-limits";
    static final String REQUIRE_PHONE_REGISTRATION = "app.auth.require-phone-registration";
    static final String REQUIRE_VERIFIED_PHONE = "app.auth.require-verified-phone";
    static final String ANDROID_MIN_VERSION_CODE = "app.client-version.android.min-version-code";
    static final String APP_CHECK_REPLAY_MODE = "app.auth.app-check.replay-mode";

    /**
     * AUTH-D29 (rule {@code phone-first-rollout}, staging and prod only — tests and local flip the flags freely):
     * {@code APP_AUTH_REQUIRE_PHONE_REGISTRATION} or {@code APP_AUTH_REQUIRE_VERIFIED_PHONE} true needs
     * {@code APP_ANDROID_MIN_VERSION_CODE} &ge; {@link ClientBuildFloors#PHONE_FIRST_MIN_VERSION_CODE};
     * {@code APP_AUTH_APP_CHECK_REPLAY=ENFORCE} needs it &ge; {@link ClientBuildFloors#APP_CHECK_LIMITED_USE_MIN_VERSION_CODE}
     * — otherwise builds that still pass the forced-update gate would be locked out. Bound as the properties beans bind
     * them; a value that cannot be bound fails closed with this rule. Logs the effective flags and floors at INFO.
     */
    private static void checkPhoneFirstRollout(Environment env, Log log, List<String> violations) {
        boolean requirePhoneRegistration;
        boolean requireVerifiedPhone;
        int minVersionCode;
        AppCheckMode replayMode;
        try {
            Binder binder = Binder.get(env);
            requirePhoneRegistration = binder.bind(REQUIRE_PHONE_REGISTRATION, Boolean.class).orElse(false);
            requireVerifiedPhone = binder.bind(REQUIRE_VERIFIED_PHONE, Boolean.class).orElse(false);
            minVersionCode = binder.bind(ANDROID_MIN_VERSION_CODE, Integer.class).orElse(0);
            replayMode = binder.bind(APP_CHECK_REPLAY_MODE, AppCheckMode.class).orElse(AppCheckMode.LOG_ONLY);
        } catch (org.springframework.boot.context.properties.bind.BindException e) {
            violations.add("rule phone-first-rollout: " + REQUIRE_PHONE_REGISTRATION + ", " + REQUIRE_VERIFIED_PHONE
                    + ", " + ANDROID_MIN_VERSION_CODE + " or " + APP_CHECK_REPLAY_MODE + " could not be bound");
            return;
        }
        log.info("Phone-first rollout: require-phone-registration=" + requirePhoneRegistration
                + " require-verified-phone=" + requireVerifiedPhone + " app-check-replay=" + replayMode
                + " android-min-version-code=" + minVersionCode
                + " phone-first-floor=" + ClientBuildFloors.PHONE_FIRST_MIN_VERSION_CODE
                + " limited-use-floor=" + ClientBuildFloors.APP_CHECK_LIMITED_USE_MIN_VERSION_CODE);
        if ((requirePhoneRegistration || requireVerifiedPhone)
                && minVersionCode < ClientBuildFloors.PHONE_FIRST_MIN_VERSION_CODE) {
            violations.add("rule phone-first-rollout: " + REQUIRE_PHONE_REGISTRATION + " / " + REQUIRE_VERIFIED_PHONE
                    + " true needs " + ANDROID_MIN_VERSION_CODE + " >= " + ClientBuildFloors.PHONE_FIRST_MIN_VERSION_CODE);
        }
        if (replayMode == AppCheckMode.ENFORCE
                && minVersionCode < ClientBuildFloors.APP_CHECK_LIMITED_USE_MIN_VERSION_CODE) {
            violations.add("rule phone-first-rollout: " + APP_CHECK_REPLAY_MODE + " ENFORCE needs "
                    + ANDROID_MIN_VERSION_CODE + " >= " + ClientBuildFloors.APP_CHECK_LIMITED_USE_MIN_VERSION_CODE);
        }
    }

    static final String APPLE_EMAIL_ADOPTION = "app.auth.social.apple-email-adoption";
    static final String IOS_MIN_BUILD_NUMBER = "app.client-version.ios.min-build-number";

    /**
     * B689 (D10 (5), rule {@code apple-email-adoption}, staging and prod only): the Apple adoption flag needs both
     * forced-update minimums at or above the first build that verifies change-password by phone. A value that cannot
     * be bound fails closed. The floors are parameters so tests can inject them.
     */
    static void checkAppleEmailAdoption(Environment env, int androidFloor, int iosFloor, Log log,
                                        List<String> violations) {
        boolean adoption;
        int androidMin;
        int iosMin;
        try {
            Binder binder = Binder.get(env);
            adoption = binder.bind(APPLE_EMAIL_ADOPTION, Boolean.class).orElse(false);
            androidMin = binder.bind(ANDROID_MIN_VERSION_CODE, Integer.class).orElse(0);
            iosMin = binder.bind(IOS_MIN_BUILD_NUMBER, Integer.class).orElse(0);
        } catch (org.springframework.boot.context.properties.bind.BindException e) {
            violations.add("rule apple-email-adoption: " + APPLE_EMAIL_ADOPTION + ", " + ANDROID_MIN_VERSION_CODE
                    + " or " + IOS_MIN_BUILD_NUMBER + " could not be bound");
            return;
        }
        log.info("Apple email adoption: enabled=" + adoption + " android-min-version-code=" + androidMin
                + " ios-min-build-number=" + iosMin + " android-floor=" + androidFloor + " ios-floor=" + iosFloor);
        if (adoption && (androidMin < androidFloor || iosMin < iosFloor)) {
            violations.add("rule apple-email-adoption: " + APPLE_EMAIL_ADOPTION + " true needs "
                    + ANDROID_MIN_VERSION_CODE + " >= " + androidFloor + " and " + IOS_MIN_BUILD_NUMBER + " >= "
                    + iosFloor);
        }
    }

    private static void addIfAbove(List<String> loosened, String key, long value, long defaultValue) {
        if (value > defaultValue) {
            loosened.add(AUTH_LIMITS_PREFIX + "." + key);
        }
    }

    static final String VIRTUAL_THREADS = "spring.threads.virtual.enabled";
    /** First Java release in which a virtual thread blocked on a monitor no longer pins its carrier (JEP 491). */
    private static final int FIRST_JAVA_WITHOUT_PINNING = 24;

    /**
     * Phase 753 (D8, rule {@code virtual-threads-java}): outside local, virtual threads need Java 24 or newer. Also
     * catches a Railway variable, which no test can see. A value that cannot be bound fails closed.
     */
    private static void checkVirtualThreads(Environment env, int javaFeature, List<String> violations) {
        boolean enabled;
        try {
            enabled = Binder.get(env).bind(VIRTUAL_THREADS, Boolean.class).orElse(false);
        } catch (org.springframework.boot.context.properties.bind.BindException e) {
            enabled = true;
        }
        if (enabled && javaFeature < FIRST_JAVA_WITHOUT_PINNING) {
            violations.add("rule virtual-threads-java: " + VIRTUAL_THREADS + " must be false below Java "
                    + FIRST_JAVA_WITHOUT_PINNING);
        }
    }

    private static void checkRailwayName(Environment env, DeployEnvironment environment, List<String> violations) {
        String railway = env.getProperty(RAILWAY_ENV_VAR);
        if (isBlank(railway)) {
            return;
        }
        String normalised = railway.strip().toLowerCase(Locale.ROOT);
        boolean matches = switch (environment) {
            case PROD -> normalised.equals("production") || normalised.equals("prod");
            case STAGING -> normalised.equals("staging");
            case LOCAL -> false;
        };
        if (!matches) {
            violations.add("rule railway-environment-name: " + RAILWAY_ENV_VAR + " does not match beautica.environment");
        }
    }

    private static void checkR2Bucket(Environment env, DeployEnvironment environment, List<String> violations) {
        if (!r2Enabled(env)) {
            if (environment == DeployEnvironment.PROD) {
                violations.add("rule prod-r2-enabled: app.cloudflare-r2.enabled must be true in prod");
            }
            return;
        }
        String expected = environment == DeployEnvironment.PROD ? PROD_BUCKET : STAGING_BUCKET;
        if (!expected.equals(env.getProperty("app.cloudflare-r2.bucket", ""))) {
            violations.add("rule r2-bucket-name: app.cloudflare-r2.bucket must be the exact "
                    + environment.token() + " bucket name");
        }
        checkPrivateR2Bucket(env, environment, violations);
    }

    /**
     * Phase 622 (MED-66) — the PRIVATE client-note bucket must belong to the environment: the exact
     * {@value #STAGING_PRIVATE_BUCKET} / {@value #PROD_PRIVATE_BUCKET} name (never the public media bucket), and in
     * prod both private credentials must be set (rule {@code prod-r2-private-credentials}; keyed on
     * {@code beautica.environment}, not the Spring profile). Names the rule and the property only.
     */
    private static void checkPrivateR2Bucket(Environment env, DeployEnvironment environment, List<String> violations) {
        boolean prod = environment == DeployEnvironment.PROD;
        boolean credentialsMissing = isBlank(env.getProperty("app.cloudflare-r2-private.access-key-id"))
                || isBlank(env.getProperty("app.cloudflare-r2-private.secret-access-key"));
        if (prod && credentialsMissing) {
            violations.add("rule prod-r2-private-credentials: app.cloudflare-r2-private.access-key-id and "
                    + "app.cloudflare-r2-private.secret-access-key must both be set in prod");
        }
        if (!prod && credentialsMissing) {
            // Private storage is disabled off prod (PrivateS3Config): there is no bucket to fingerprint.
            return;
        }
        String bucket = env.getProperty("app.cloudflare-r2-private.bucket", "");
        String expected = prod ? PROD_PRIVATE_BUCKET : STAGING_PRIVATE_BUCKET;
        if (!expected.equals(bucket) || bucket.equals(env.getProperty("app.cloudflare-r2.bucket", ""))) {
            violations.add("rule r2-private-bucket-name: app.cloudflare-r2-private.bucket must be the exact "
                    + environment.token() + " private notes bucket name and differ from app.cloudflare-r2.bucket");
        }
        String privateKeyId = env.getProperty("app.cloudflare-r2-private.access-key-id", "");
        if (!privateKeyId.isBlank() && privateKeyId.equals(env.getProperty("app.cloudflare-r2.access-key-id", ""))) {
            violations.add("rule r2-private-token-distinct: app.cloudflare-r2-private.access-key-id must differ from "
                    + "app.cloudflare-r2.access-key-id (one R2 token per bucket)");
        }
    }

    /**
     * Link-building URLs must be real, public https origins outside LOCAL (fail closed): a missing value or a
     * localhost default would otherwise ship e-mail links nobody can open. Messages name the rule and the
     * property only, never the value.
     */
    private static void checkLinkBaseUrls(Environment env, DeployEnvironment environment, List<String> violations) {
        boolean prod = environment == DeployEnvironment.PROD;
        String publicHost = checkLinkUrl(env, "app.public-base-url", "public-base-url", true, prod, violations);
        if (!prod && publicHost != null && !hasStagingLabel(publicHost)) {
            violations.add("rule staging-public-base-url-name: app.public-base-url host must have a staging DNS label in staging");
        }
        checkLinkUrl(env, "app.frontend.base-url", "frontend-base-url", true, prod, violations);
        if (r2Enabled(env)) {
            checkLinkUrl(env, "app.cloudflare-r2.public-url", "r2-public-url", false, prod, violations);
        }
    }

    /** @return the normalised host when the URL passed the https/host rules, else {@code null} */
    private static String checkLinkUrl(Environment env, String property, String ruleKey, boolean checkShape,
                                       boolean prod, List<String> violations) {
        String raw = readOrNull(env, property);
        String host = null;
        URI uri = null;
        if (!isBlank(raw)) {
            try {
                uri = new URI(raw.strip());
                host = uri.getHost() == null ? null : normaliseHost(uri.getHost());
            } catch (URISyntaxException e) {
                uri = null;
            }
        }
        if (uri == null || host == null || host.isEmpty() || !"https".equalsIgnoreCase(uri.getScheme()) || isInternalHost(host)
                || isIpLiteralOrSingleLabel(host)) {
            violations.add("rule " + ruleKey + "-https: " + property + " must be https and non-loopback");
            return null;
        }
        // The link builders use the raw value, so surrounding whitespace and userinfo must be rejected outright.
        if (!raw.equals(raw.strip())) {
            violations.add("rule " + ruleKey + "-shape: " + property + " must have no surrounding whitespace");
        }
        if (uri.getRawUserInfo() != null) {
            violations.add("rule " + ruleKey + "-userinfo: " + property + " must not contain userinfo");
        }
        String trimmed = raw.strip();
        if (checkShape && (uri.getRawQuery() != null || uri.getRawFragment() != null || trimmed.contains("?")
                || trimmed.contains("#") || trimmed.endsWith("/"))) {
            violations.add("rule " + ruleKey + "-shape: " + property
                    + " must have no query, fragment or trailing slash");
        }
        // A CORS origin has no path, so a base URL with one (https://api.x.ua/api) can never match it.
        if ("public-base-url".equals(ruleKey) && uri.getRawPath() != null && !uri.getRawPath().isEmpty()) {
            violations.add("rule " + ruleKey + "-path: " + property + " must have no path (origin only)");
        }
        if (prod && (host.contains("staging") || isPlaceholderDomain(host))) {
            violations.add("rule prod-" + ruleKey + "-host: " + property
                    + " must not be a staging or reserved/placeholder host in prod");
        }
        return host;
    }

    /**
     * The key guarding {@code /api/v1/internal/**} must be a real secret outside LOCAL: not blank, not the
     * well-known dev default, and at least {@value #MIN_INTERNAL_API_KEY_LENGTH} chars. Messages name the rule and
     * property only, never the value.
     */
    private static void checkInternalApiKey(Environment env, List<String> violations) {
        String key = readOrNull(env, "app.internal-api-key");
        if (isBlank(key)) {
            violations.add("rule internal-api-key-blank: app.internal-api-key (INTERNAL_API_KEY) must be set");
        } else if (DEV_INTERNAL_API_KEY.equals(key.strip())) {
            violations.add("rule internal-api-key-default: app.internal-api-key must not be the dev default");
        } else if (key.strip().length() < MIN_INTERNAL_API_KEY_LENGTH) {
            violations.add("rule internal-api-key-length: app.internal-api-key must be at least "
                    + MIN_INTERNAL_API_KEY_LENGTH + " characters");
        }
    }

    /**
     * B501 — the catalog-only key ({@code INTERNAL_CATALOG_KEY}) is optional on prod and staging (blank = disabled),
     * but when set it must be a real secret of at least {@value #MIN_INTERNAL_API_KEY_LENGTH} chars and must differ
     * from {@code INTERNAL_API_KEY}: an equal value would make the Worker's scoped key the master key. Messages name
     * the rule and property only, never a value.
     */
    private static void checkInternalCatalogKey(Environment env, List<String> violations) {
        String catalogKey = readOrNull(env, "app.internal-catalog-key");
        if (isBlank(catalogKey)) {
            return;
        }
        String key = catalogKey.strip();
        if (key.length() < MIN_INTERNAL_API_KEY_LENGTH) {
            violations.add("rule internal-catalog-key-length: app.internal-catalog-key (INTERNAL_CATALOG_KEY) must be"
                    + " at least " + MIN_INTERNAL_API_KEY_LENGTH + " characters when set");
        }
        String masterKey = readOrNull(env, "app.internal-api-key");
        if (masterKey != null && key.equals(masterKey.strip())) {
            violations.add("rule internal-catalog-key-reused: app.internal-catalog-key (INTERNAL_CATALOG_KEY) must"
                    + " differ from app.internal-api-key (INTERNAL_API_KEY)");
        }
    }

    /**
     * The value the {@code @ConfigurationProperties} bean will actually bind (Phase 374 audit): {@link Binder} applies
     * relaxed binding, so an env-var spelling such as {@code APP_MAIL_BREVOAPI_BASEURL} — which
     * {@link Environment#getProperty} does not map back to {@code app.mail.brevo-api.base-url} — is seen here too.
     * An unbound value or an unresolvable placeholder counts as unset.
     */
    private static String boundOrNull(Environment env, String property) {
        try {
            return Binder.get(env).bind(property, String.class).orElse(null);
        } catch (org.springframework.boot.context.properties.bind.BindException e) {
            return null;
        }
    }

    /** An unresolvable placeholder (no default, env var absent) counts as unset. */
    private static String readOrNull(Environment env, String property) {
        try {
            return env.getProperty(property);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String normaliseHost(String host) {
        String h = host.strip().toLowerCase(Locale.ROOT);
        return h.endsWith(".") ? h.substring(0, h.length() - 1) : h;
    }

    /**
     * IP literals (bracketed IPv6, or any host whose last label is numeric / {@code 0x..}, which covers decimal,
     * octal, hex and dotted IPv4 forms) and single-label hosts are never a public DNS origin. A real TLD is never
     * numeric, so this does not reject hex-looking domains such as {@code cafe.de}.
     */
    private static boolean isIpLiteralOrSingleLabel(String host) {
        if (host.startsWith("[") || host.indexOf('.') < 0) {
            return true;
        }
        String last = host.substring(host.lastIndexOf('.') + 1);
        return last.matches("[0-9]+|0x[0-9a-f]*");
    }

    /** A whole DNS label equal to {@code staging}, or starting with {@code staging-} / ending with {@code -staging}. */
    private static boolean hasStagingLabel(String host) {
        for (String label : host.split("\\.")) {
            if (label.equals("staging") || label.startsWith("staging-") || label.endsWith("-staging")) {
                return true;
            }
        }
        return false;
    }

    /** Reserved test TLDs and the RFC 2606 example domains, including their subdomains. Input is lower-case. */
    private static boolean isPlaceholderDomain(String domain) {
        return RESERVED_TEST_TLDS.stream().anyMatch(domain::endsWith)
                || RESERVED_EXAMPLE_DOMAINS.stream().anyMatch(d -> domain.equals(d) || domain.endsWith("." + d));
    }

    private static boolean isInternalHost(String host) {
        return isLoopback(host) || host.endsWith(".localhost") || host.equals("10.0.2.2")
                || host.equals("railway.internal") || host.endsWith(".railway.internal");
    }

    private static void checkProd(Environment env, List<String> violations) {
        String host = mailHost(env);
        if (isLoopback(host) || host.startsWith("mailpit")) {
            violations.add("rule prod-mail-host: spring.mail.host must not be loopback or a mailpit host in prod");
        }
        SmsMode smsMode = smsModeOf(env);
        if (smsMode != SmsMode.TURBOSMS && smsMode != SmsMode.SMSCLUB) {
            violations.add("rule prod-sms-mode: beautica.sms.mode must be turbosms or smsclub in prod");
        }
        checkProdTelegram(env, violations);
        checkProdTelegramBot(env, violations);
        String support = supportEmail(env);
        if (!isEmailShaped(support) || isPlaceholderDomain(support.substring(support.lastIndexOf('@') + 1))) {
            violations.add("rule prod-support-email: app.support.email must be a real address (local@domain.tld, not a reserved test domain) in prod");
        }
        // Phase 367 D5: without these the app boots "healthy" but guest OTP 503s / admin mail goes to the yml default.
        // Phase 439: the provider token rules follow the active mode; the inactive provider's token is not required
        // (keep TURBOSMS_TOKEN set for one release anyway, so a mode rollback works).
        if (smsMode == SmsMode.TURBOSMS) {
            checkProdTurbosmsToken(env, violations);
        } else if (smsMode == SmsMode.SMSCLUB) {
            checkProdSmsClub(env, violations);
        }
        // The raw env var, not app.admin-email: that property carries the silent yml default.
        String adminEmail = readOrNull(env, "ADMIN_EMAIL");
        if (isBlank(adminEmail) || !isEmailShaped(adminEmail.strip())) {
            violations.add("rule prod-admin-email-unset: ADMIN_EMAIL must be explicitly set to an e-mail address in prod");
        } else if (isPlaceholderDomain(domainOf(adminEmail))) {
            violations.add("rule prod-admin-email-placeholder: ADMIN_EMAIL must not use a reserved test/example domain in prod");
        }
        checkProdTurnstile(env, violations);
        checkProdAppCheck(env, violations);
        checkProdSocialJwksUrl(env, violations);
        checkProdAppleUrls(env, violations);
        checkProdReviewInviteLink(env, violations);
        // The EFFECTIVE recipient: APP_ADMIN_EMAIL (relaxed binding of app.admin-email) overrides ADMIN_EMAIL.
        String effective = readOrNull(env, "app.admin-email");
        if (!isBlank(effective) && !effective.strip().equalsIgnoreCase(adminEmail == null ? "" : adminEmail.strip())
                && (!isEmailShaped(effective.strip()) || isPlaceholderDomain(domainOf(effective)))) {
            violations.add("rule prod-admin-email-effective: app.admin-email (APP_ADMIN_EMAIL override) must be a real "
                    + "address (not a reserved test/example domain) in prod");
        }
    }

    private static void checkProdTurbosmsToken(Environment env, List<String> violations) {
        String smsToken = firstNonBlank(readOrNull(env, "TURBOSMS_TOKEN"), readOrNull(env, "app.sms.turbosms.token"));
        if (isBlank(smsToken)) {
            violations.add("rule prod-turbosms-token-blank: TURBOSMS_TOKEN (app.sms.turbosms.token) must be set in prod");
        } else if (isPlaceholderSecret(smsToken)) {
            violations.add("rule prod-turbosms-token-placeholder: TURBOSMS_TOKEN (app.sms.turbosms.token) must be a real "
                    + "token (at least " + MIN_SMS_TOKEN_LENGTH + " characters, not a placeholder) in prod");
        }
    }

    /**
     * Phase 439 D4 — {@code beautica.sms.mode=smsclub} in prod: a real {@code SMSCLUB_TOKEN} and a non-blank sender
     * name. An unbound sender name falls back to the {@code SmsClubProperties} default ({@code Beauty}); only an
     * explicitly blank one is a violation. Names the rule and the property only, never a value.
     */
    private static void checkProdSmsClub(Environment env, List<String> violations) {
        String token = smsClubToken(env);
        if (isBlank(token)) {
            violations.add("rule prod-smsclub-token-blank: SMSCLUB_TOKEN (app.sms.smsclub.token) must be set in prod "
                    + "when beautica.sms.mode=smsclub");
        } else if (isPlaceholderSecret(token, MIN_SMSCLUB_TOKEN_LENGTH)) {
            violations.add("rule prod-smsclub-token-placeholder: SMSCLUB_TOKEN (app.sms.smsclub.token) must be a real "
                    + "token (at least " + MIN_SMSCLUB_TOKEN_LENGTH + " characters, not a placeholder) in prod");
        }
        String rawSender = readOrNull(env, "SMSCLUB_SENDER_NAME");
        String boundSender = boundOrNull(env, "app.sms.smsclub.sender-name");
        if ((rawSender != null && rawSender.isBlank()) || (boundSender != null && boundSender.isBlank())) {
            violations.add("rule prod-smsclub-sender-blank: SMSCLUB_SENDER_NAME (app.sms.smsclub.sender-name) must not "
                    + "be blank in prod when beautica.sms.mode=smsclub");
        }
        checkSmsClubUrls(env, violations, "prod");
    }

    /**
     * Phase 439 audit-fix / 669: the Bearer token rides every send and balance call, so only the real SMSClub
     * endpoints may receive it (same intent as prod-brevo-api-base-url / prod-telegram-api-base-url); unset resolves
     * to the default. Rules: {@code <env>-smsclub-base-url} and {@code <env>-smsclub-balance-url}.
     */
    private static void checkSmsClubUrls(Environment env, List<String> violations, String rulePrefix) {
        String baseUrl = boundOrNull(env, SMSCLUB_BASE_URL_PROPERTY);
        if (baseUrl != null && !SmsClubProperties.DEFAULT_BASE_URL.equals(baseUrl)) {
            violations.add("rule " + rulePrefix + "-smsclub-base-url: " + SMSCLUB_BASE_URL_PROPERTY
                    + " must be exactly " + SmsClubProperties.DEFAULT_BASE_URL + " in " + rulePrefix);
        }
        String balanceUrl = boundOrNull(env, SMSCLUB_BALANCE_URL_PROPERTY);
        if (balanceUrl != null && !SmsClubProperties.DEFAULT_BALANCE_URL.equals(balanceUrl)) {
            violations.add("rule " + rulePrefix + "-smsclub-balance-url: " + SMSCLUB_BALANCE_URL_PROPERTY
                    + " must be exactly " + SmsClubProperties.DEFAULT_BALANCE_URL + " in " + rulePrefix);
        }
    }

    static final String SMSCLUB_BASE_URL_PROPERTY = "app.sms.smsclub.base-url";
    static final String SMSCLUB_BALANCE_URL_PROPERTY = "app.sms.smsclub.balance-url";

    private static String smsClubToken(Environment env) {
        return firstNonBlank(readOrNull(env, "SMSCLUB_TOKEN"), readOrNull(env, "app.sms.smsclub.token"));
    }

    static final String TELEGRAM_API_ORIGIN = "https://api.telegram.org";
    private static final String TELEGRAM_BOT_TOKEN_PROPERTY = "app.telegram.bot-token";
    private static final String TELEGRAM_BOT_USERNAME_PROPERTY = "app.telegram.bot-username";

    /**
     * Phase 404 audit. {@code prod-telegram-mode}: with the channel on, prod must deliver for real — capture would
     * silently mail guests' reminders to a capture inbox instead of Telegram. {@code prod-telegram-api-base-url}: the
     * bot token travels in the URL path of every call, so only the real Bot API origin may receive it in prod (same
     * intent as {@code prod-brevo-api-base-url}); unset resolves to the binding default. Names rules only, no values.
     */
    private static void checkProdTelegram(Environment env, List<String> violations) {
        if (telegramEnabled(env) && telegramModeOf(env) != TelegramMode.LIVE) {
            violations.add("rule prod-telegram-mode: app.telegram.mode must be live in prod when app.telegram.enabled=true");
        }
        String baseUrl = boundOrNull(env, "app.telegram.api-base-url");
        if (baseUrl != null && !TELEGRAM_API_ORIGIN.equals(baseUrl)) {
            violations.add("rule prod-telegram-api-base-url: app.telegram.api-base-url must be exactly "
                    + TELEGRAM_API_ORIGIN + " in prod");
        }
    }

    /**
     * Phase 432 audit-fix cycle 2. {@code prod-telegram-is-prod-bot}: with the channel on in live mode, prod must talk
     * to the prod bot only — a copied staging token would deliver real customers' reminders through the public test
     * bot with the allow-all list. Every non-blank token (raw env var and bound property, checked separately) must
     * carry {@link #PROD_TELEGRAM_BOT_ID}, a malformed one counts as not the prod bot (fail closed), and every
     * non-blank username must be {@link #PROD_TELEGRAM_BOT_USERNAME} (case-insensitive, {@code @} stripped). A blank
     * value is left to {@code TelegramProperties}, which fails the same cell at bind time. Flag off or capture mode:
     * not checked, so prod boots dark with whatever token is set. Names the rule only — never token, id or username.
     */
    private static void checkProdTelegramBot(Environment env, List<String> violations) {
        if (!telegramEnabled(env) || telegramModeOf(env) != TelegramMode.LIVE) {
            return;
        }
        boolean otherBot = false;
        for (String raw : new String[]{readOrNull(env, "TELEGRAM_BOT_TOKEN"), boundOrNull(env, TELEGRAM_BOT_TOKEN_PROPERTY)}) {
            if (!isBlank(raw)) {
                String token = raw.strip();
                otherBot |= !TelegramProperties.BOT_TOKEN.matcher(token).matches()
                        || !isProdBotId(token.substring(0, token.indexOf(':')));
            }
        }
        for (String raw : new String[]{readOrNull(env, "TELEGRAM_BOT_USERNAME"), boundOrNull(env, TELEGRAM_BOT_USERNAME_PROPERTY)}) {
            otherBot |= !isBlank(raw) && !isProdBotUsername(raw);
        }
        if (otherBot) {
            violations.add("rule prod-telegram-is-prod-bot: TELEGRAM_BOT_TOKEN / app.telegram.bot-token and "
                    + "TELEGRAM_BOT_USERNAME / app.telegram.bot-username must be the prod bot's in prod when "
                    + "app.telegram.enabled=true and mode=live");
        }
    }

    /** Same resolution as {@code TelegramProperties}; an unconvertible value reads as off (TelegramConfig fails it). */
    private static boolean telegramEnabled(Environment env) {
        return boundFlag(env, "app.telegram.enabled");
    }

    /**
     * Binds a boolean flag exactly as its {@code @ConfigurationProperties} consumer does (Spring's conversion also
     * accepts {@code 1}/{@code on}/{@code yes}, which {@code Boolean.parseBoolean} reads as {@code false}). Unset or
     * unconvertible → {@code false}; the consumer's own binding fails boot on an unconvertible value.
     */
    private static boolean boundFlag(Environment env, String property) {
        try {
            return Binder.get(env).bind(property, Boolean.class).orElse(false);
        } catch (org.springframework.boot.context.properties.bind.BindException e) {
            return false;
        }
    }

    /** Unset → {@link TelegramMode#LIVE}, the binding default; an unconvertible value is not live. */
    private static TelegramMode telegramModeOf(Environment env) {
        try {
            return Binder.get(env).bind("app.telegram.mode", TelegramMode.class).orElse(TelegramMode.LIVE);
        } catch (org.springframework.boot.context.properties.bind.BindException e) {
            return null;
        }
    }

    /**
     * Phase 400 audit cycle 1 / 2026-11-05 fix. The review-invite SMS carries a single-use review token; its link is
     * {@code {app.frontend.base-url}/r/{token}}, so in PROD with review invites enabled the frontend origin must be
     * exactly {@value ReviewInviteProperties#PROD_ORIGIN} (the website that serves the review page) — tokens cannot be
     * shipped to another host. Invites disabled send nothing, so the rule does not apply. Names the rule and property
     * only — never the configured value.
     */
    private static void checkProdReviewInviteLink(Environment env, List<String> violations) {
        if (!boundFlag(env, "app.booking.review-invite.enabled")) {
            return;
        }
        String origin = boundOrNull(env, "app.frontend.base-url");
        if (origin == null || !ReviewInviteProperties.PROD_ORIGIN.equals(origin.strip())) {
            violations.add("rule prod-review-invite-sms-link: app.frontend.base-url must be "
                    + ReviewInviteProperties.PROD_ORIGIN + " in prod when review invites are enabled");
        }
    }

    /**
     * Phase 382 D7. Cloudflare's published always-pass / always-fail / forced-interaction TEST secrets
     * ({@code 1x}/{@code 2x}/{@code 3x} + 31 zeros + {@code AA}, 35 chars). The phase doc spells the
     * quantifier {@code {33}}, which does not match its own staging default; {@code {31}} is the real shape.
     */
    private static final java.util.regex.Pattern TURNSTILE_TEST_SECRET =
            java.util.regex.Pattern.compile("^[123]x0{31}AA$");

    private static final String TURNSTILE_SITEVERIFY_URL = "https://challenges.cloudflare.com/turnstile/v0/siteverify";

    /**
     * B514 (AUTH-54, D5) — prod (without staging) must check App Check: {@code OFF} is refused, {@code LOG_ONLY} stays
     * allowed as the incident lever (e.g. a Play Integrity outage). Unset means the yml default ENFORCE. The JWKS URL,
     * when overridden, must be Google's: a redirected key set would let any self-signed token pass.
     */
    private static void checkProdAppCheck(Environment env, List<String> violations) {
        String mode = boundOrNull(env, "app.auth.app-check.mode");
        if (mode != null && "OFF".equalsIgnoreCase(mode.strip())) {
            violations.add("rule prod-app-check-off: app.auth.app-check.mode (APP_AUTH_APP_CHECK_MODE) must be "
                    + "ENFORCE or LOG_ONLY in prod");
        }
        String jwksUrl = boundOrNull(env, "app.auth.app-check.jwks-url");
        if (jwksUrl != null && !AppCheckProperties.GOOGLE_JWKS_URL.equals(jwksUrl.strip())) {
            violations.add("rule prod-app-check-jwks-url: app.auth.app-check.jwks-url must be exactly "
                    + AppCheckProperties.GOOGLE_JWKS_URL + " in prod");
        }
    }

    /** B671 — prod verifies Google ID tokens only against Google's own signing keys. */
    private static void checkProdSocialJwksUrl(Environment env, List<String> violations) {
        String jwksUrl = boundOrNull(env, "app.auth.social.google.jwks-url");
        if (jwksUrl != null && !SocialAuthProperties.GOOGLE_JWKS_URL.equals(jwksUrl.strip())) {
            violations.add("rule prod-google-jwks-url: app.auth.social.google.jwks-url must be exactly "
                    + SocialAuthProperties.GOOGLE_JWKS_URL + " in prod");
        }
    }

    /**
     * B687 (B-Q1) — prod trusts Apple's keys and sends Apple codes and refresh tokens only to Apple: the three URLs,
     * when overridden, must be exactly Apple's.
     */
    private static void checkProdAppleUrls(Environment env, List<String> violations) {
        checkProdAppleUrl(env, violations, "jwks-url", SocialAuthProperties.APPLE_JWKS_URL);
        checkProdAppleUrl(env, violations, "token-url", SocialAuthProperties.APPLE_TOKEN_URL);
        checkProdAppleUrl(env, violations, "revoke-url", SocialAuthProperties.APPLE_REVOKE_URL);
    }

    private static void checkProdAppleUrl(Environment env, List<String> violations, String key, String expected) {
        String url = boundOrNull(env, "app.auth.social.apple." + key);
        if (url != null && !expected.equals(url.strip())) {
            violations.add("rule prod-apple-" + key + ": app.auth.social.apple." + key + " must be exactly "
                    + expected + " in prod");
        }
    }

    /**
     * B514 (AUTH-54) — LOG_ONLY is allowed in prod but never silent: ERROR at boot (an alert), repeated hourly by
     * {@link AppCheckLogOnlyAlarm} while it stays on.
     */
    private static void alertAppCheckLogOnly(Environment env, Log log) {
        String mode = boundOrNull(env, "app.auth.app-check.mode");
        if (mode != null && "LOG_ONLY".equalsIgnoreCase(mode.strip())) {
            log.error(AppCheckLogOnlyAlarm.LOG_ONLY_ALERT);
        }
    }

    private static void checkProdTurnstile(Environment env, List<String> violations) {
        if (!boundFlag(env, "app.turnstile.enabled")) {
            violations.add("rule prod-turnstile-disabled: app.turnstile.enabled must be true in prod");
        }
        // Phase 382 audit: a redirected siteverify URL would send the real secret and every visitor token to a
        // third party (or to a stub that always says success). Prod must call exactly Cloudflare.
        String siteverifyUrl = boundOrNull(env, "app.turnstile.siteverify-url");
        if (siteverifyUrl == null || !TURNSTILE_SITEVERIFY_URL.equals(siteverifyUrl.strip())) {
            violations.add("rule prod-turnstile-siteverify-url: app.turnstile.siteverify-url must be exactly "
                    + TURNSTILE_SITEVERIFY_URL + " in prod");
        }
        String secret = boundOrNull(env, "app.turnstile.secret-key");
        if (isBlank(secret)) {
            violations.add("rule prod-turnstile-secret-blank: TURNSTILE_SECRET_KEY (app.turnstile.secret-key) must be set in prod");
        } else if (TURNSTILE_TEST_SECRET.matcher(secret.strip()).matches()) {
            violations.add("rule prod-turnstile-secret-test-key: TURNSTILE_SECRET_KEY must not be a Cloudflare test secret in prod");
        }
        checkProdTurnstileActions(env, violations);
    }

    /** The widget actions the website renders (application-prod.yml); Cloudflare echoes them back in siteverify. */
    static final String TURNSTILE_OTP_ACTION = "otp_send";
    static final String TURNSTILE_REVIEW_ACTION = "review_submit";

    /**
     * Phase 401 audit-fix. An empty expected action switches the siteverify action check off ({@code TurnstileVerifier}),
     * so a token solved for one widget would be accepted by the other route. In prod both must be the exact actions the
     * website renders: {@value #TURNSTILE_OTP_ACTION} (OTP send) and {@value #TURNSTILE_REVIEW_ACTION} (guest review
     * page). Names the rule and properties only.
     */
    private static void checkProdTurnstileActions(Environment env, List<String> violations) {
        if (!TURNSTILE_OTP_ACTION.equals(stripped(boundOrNull(env, "app.turnstile.expected-action")))
                || !TURNSTILE_REVIEW_ACTION.equals(stripped(boundOrNull(env, "app.turnstile.review-expected-action")))) {
            violations.add("rule prod-turnstile-action: app.turnstile.expected-action must be " + TURNSTILE_OTP_ACTION
                    + " and app.turnstile.review-expected-action must be " + TURNSTILE_REVIEW_ACTION + " in prod");
        }
    }

    private static String stripped(String value) {
        return value == null ? null : value.strip();
    }

    /** Lower-cased domain of an e-mail address, trailing dot removed. */
    private static String domainOf(String email) {
        String e = email.strip().toLowerCase(Locale.ROOT);
        String domain = e.substring(e.lastIndexOf('@') + 1);
        return domain.endsWith(".") ? domain.substring(0, domain.length() - 1) : domain;
    }

    private static String firstNonBlank(String a, String b) {
        return isBlank(a) ? b : a;
    }

    /**
     * Too short to be a real provider token, or an obvious operator placeholder. TurboSMS does not document a
     * token length (its API page only calls it the HTTP API key from the cabinet), so the floor is deliberately
     * conservative: real keys are long random strings, never a short word.
     */
    private static boolean isPlaceholderSecret(String value) {
        return isPlaceholderSecret(value, MIN_SMS_TOKEN_LENGTH);
    }

    /** As {@link #isPlaceholderSecret(String)}, with a provider-specific length floor. */
    private static boolean isPlaceholderSecret(String value, int minLength) {
        String v = value.strip().toLowerCase(Locale.ROOT);
        return v.length() < minLength || SECRET_PLACEHOLDERS.contains(v);
    }

    /**
     * Phase 367 D9: prod may boot before Brevo exists ({@code BREVO_SMTP_LOGIN}/{@code BREVO_SMTP_KEY} set to
     * {@value #BREVO_PENDING}); the degraded mail state is logged, never fatal. Names the rule only, no values.
     */
    private static void warnBrevoUnconfigured(Environment env, Log log) {
        if (brevoPending(env)) {
            log.warn("rule prod-brevo-unconfigured: spring.mail.username/password (BREVO_SMTP_LOGIN/BREVO_SMTP_KEY) "
                    + "are blank or PENDING; outbound e-mail is not delivered until Brevo is configured");
        }
    }

    /**
     * Phase 374 D8: with {@code app.mail.transport=brevo-api} a blank or {@value #BREVO_PENDING} {@code BREVO_API_KEY}
     * fails the prod boot (replaces the {@code prod-brevo-unconfigured} WARN for this transport). Names the env var only.
     */
    private static void checkBrevoApi(Environment env, List<String> violations) {
        if (brevoApiKeyPending(env)) {
            violations.add("rule prod-brevo-api-key-missing: BREVO_API_KEY (app.mail.brevo-api.api-key) must be set "
                    + "in prod when app.mail.transport is brevo-api");
        }
        // The key is sent to this origin on every request: only the real Brevo API may receive it in prod. The
        // override exists for WireMock outside prod. Unset resolves to the binding default (the Brevo origin).
        String baseUrl = boundOrNull(env, BREVO_API_BASE_URL_PROPERTY);
        if (baseUrl != null && !BREVO_API_ORIGIN.equals(baseUrl)) {
            violations.add("rule prod-brevo-api-base-url: " + BREVO_API_BASE_URL_PROPERTY + " must be exactly "
                    + BREVO_API_ORIGIN + " in prod");
        }
        String logoUrl = boundOrNull(env, LOGO_URL_PROPERTY);
        if (logoUrl == null || !logoUrl.startsWith(PROD_LOGO_URL_PREFIX)) {
            violations.add("rule prod-mail-logo-url: " + LOGO_URL_PROPERTY + " must start with "
                    + PROD_LOGO_URL_PREFIX + " in prod");
        }
    }

    /** {@code true} when the effective Brevo API key is blank or the {@value #BREVO_PENDING} placeholder. */
    static boolean brevoApiKeyPending(Environment env) {
        return isBrevoPlaceholder(boundOrNull(env, BREVO_API_KEY_PROPERTY));
    }

    /** Phase 374 D2: the transport, resolved by the same rule as the bean condition. */
    static boolean brevoApiTransport(Environment env) {
        return MailTransportKind.of(env) == MailTransportKind.BREVO_API;
    }

    /** {@code true} when the mail login or key is blank or the {@value #BREVO_PENDING} placeholder (case-insensitive). */
    static boolean brevoPending(Environment env) {
        return isBrevoPlaceholder(readOrNull(env, "spring.mail.username"))
                || isBrevoPlaceholder(readOrNull(env, "spring.mail.password"));
    }

    private static boolean isBrevoPlaceholder(String value) {
        return isBlank(value) || BREVO_PENDING.equalsIgnoreCase(value.strip());
    }

    /**
     * {@code on} when push is switched on, else {@code off}. Resolves {@code FIREBASE_ENABLED} exactly as its
     * consumers do ({@code FirebaseConfig}/{@code InAppNotificationService}: {@code @Value("${FIREBASE_ENABLED:false}")}
     * through the Environment's boolean conversion, which also accepts {@code 1}/{@code yes}/{@code on}), not a
     * stricter {@code Boolean.parseBoolean} that would print {@code off} while push is actually on.
     */
    static String pushState(Environment env) {
        try {
            return Boolean.TRUE.equals(env.getProperty("FIREBASE_ENABLED", Boolean.class, false)) ? "on" : "off";
        } catch (IllegalArgumentException e) {
            return "off"; // unconvertible: the consumers fail boot on it, the banner must not throw
        }
    }

    private static void checkStaging(Environment env, List<String> violations) {
        if (brevoApiTransport(env)) {
            violations.add("rule staging-mail-transport: app.mail.transport must be smtp in staging");
        }
        String host = mailHost(env);
        boolean captureHost = isCaptureHost(host);
        if (!captureHost) {
            violations.add("rule staging-mail-host: spring.mail.host must be loopback, a mailpit host or a "
                    + ".railway.internal host in staging");
        }
        if (!isBlank(env.getProperty("TURBOSMS_TOKEN")) || !isBlank(env.getProperty("app.sms.turbosms.token"))) {
            violations.add("rule staging-turbosms-token-blank: TURBOSMS_TOKEN must be blank in staging");
        }
        checkStagingTelegram(env, violations);
        if (!isBlank(env.getProperty("BREVO_SMTP_KEY")) || !isBlank(env.getProperty("spring.mail.password"))) {
            violations.add("rule staging-brevo-key-blank: BREVO_SMTP_KEY must be blank in staging");
        }
        if (!isBlank(readOrNull(env, "BREVO_API_KEY")) || !isBlank(readOrNull(env, BREVO_API_KEY_PROPERTY))) {
            violations.add("rule staging-brevo-key-blank: BREVO_API_KEY must be blank in staging");
        }
        String support = supportEmail(env);
        if (!isEmailShaped(support) || !support.endsWith(".invalid")) {
            violations.add("rule staging-support-email: app.support.email must be set to a .invalid address in staging");
        }
        // Phase 439 (user decision 2026-11-07): capture is the default; smsclub is an opt-in real-phone test, and the
        // SMSClub token may be present only while that opt-in is on.
        SmsMode smsMode = smsModeOf(env);
        if (smsMode != SmsMode.CAPTURE && smsMode != SmsMode.SMSCLUB) {
            violations.add("rule staging-sms-mode: beautica.sms.mode must be capture (or smsclub for an opt-in "
                    + "real-phone test) in staging");
        }
        if (smsMode != SmsMode.SMSCLUB && !isBlank(smsClubToken(env))) {
            violations.add("rule staging-smsclub-token-present: SMSCLUB_TOKEN must be blank in staging unless "
                    + "beautica.sms.mode=smsclub");
        }
        // Phase 669 R4: real smsclub mode with a token must send it only to the real endpoints; capture / blank token
        // stays unpinned so WireMock tests are unaffected.
        if (smsMode == SmsMode.SMSCLUB && !isBlank(smsClubToken(env))) {
            checkSmsClubUrls(env, violations, "staging");
        }
        // Phase 382 D7: a REAL secret on staging is a leak risk and would reject the test widget's dummy token.
        String turnstileSecret = boundOrNull(env, "app.turnstile.secret-key");
        if (isBlank(turnstileSecret) || !TURNSTILE_TEST_SECRET.matcher(turnstileSecret.strip()).matches()) {
            violations.add("rule staging-turnstile-secret-not-test-key: TURNSTILE_SECRET_KEY must be a Cloudflare "
                    + "test secret (or unset, for the default) in staging");
        }
    }

    /**
     * Phase 432 D1/D2 (replaces 404's {@code staging-telegram-token-blank}): staging runs its own bot, so a token is
     * allowed, but never the prod bot's. Both rules run whatever {@code app.telegram.enabled} is. The raw env var and
     * the bound property are checked separately, so neither spelling can hide the other. Messages name the rule and
     * the properties only — never the token, the bot id or the username.
     */
    private static void checkStagingTelegram(Environment env, List<String> violations) {
        boolean prodBot = false;
        boolean malformed = false;
        for (String raw : new String[]{readOrNull(env, "TELEGRAM_BOT_TOKEN"), boundOrNull(env, TELEGRAM_BOT_TOKEN_PROPERTY)}) {
            if (isBlank(raw)) {
                continue;
            }
            String token = raw.strip();
            if (!TelegramProperties.BOT_TOKEN.matcher(token).matches()) {
                malformed = true;
            } else if (isProdBotId(token.substring(0, token.indexOf(':')))) {
                prodBot = true;
            }
        }
        for (String raw : new String[]{readOrNull(env, "TELEGRAM_BOT_USERNAME"), boundOrNull(env, TELEGRAM_BOT_USERNAME_PROPERTY)}) {
            prodBot |= isProdBotUsername(raw);
        }
        if (prodBot) {
            violations.add("rule staging-telegram-not-prod-bot: TELEGRAM_BOT_TOKEN / app.telegram.bot-token and "
                    + "TELEGRAM_BOT_USERNAME / app.telegram.bot-username must not be the prod bot's in staging");
        }
        if (malformed) {
            violations.add("rule staging-telegram-token-format: TELEGRAM_BOT_TOKEN / app.telegram.bot-token must be "
                    + "blank or <digits>:<base64url> in staging");
        }
    }

    /** Compared as a decimal string, so an id too long for a {@code long} cannot throw. Leading zeros are ignored. */
    private static boolean isProdBotId(String botId) {
        String id = botId.replaceFirst("^0+(?=.)", "");
        return id.equals(Long.toString(PROD_TELEGRAM_BOT_ID));
    }

    /** Telegram usernames are case-insensitive; a leading {@code @} is stripped. */
    private static boolean isProdBotUsername(String raw) {
        if (isBlank(raw)) {
            return false;
        }
        String username = raw.strip();
        if (username.startsWith("@")) {
            username = username.substring(1).strip();
        }
        return username.equalsIgnoreCase(PROD_TELEGRAM_BOT_USERNAME);
    }

    private static String supportEmail(Environment env) {
        String v = readOrNull(env, "app.support.email");
        String e = v == null ? "" : v.strip().toLowerCase(Locale.ROOT);
        return e.endsWith(".") ? e.substring(0, e.length() - 1) : e;
    }

    private static boolean isEmailShaped(String email) {
        return EMAIL_SHAPE.matcher(email).matches();
    }

    static String mailHost(Environment env) {
        String host = env.getProperty("spring.mail.host", "").strip().toLowerCase(Locale.ROOT);
        return host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
    }

    static String mailKind(Environment env) {
        if (brevoApiTransport(env)) {
            return "brevo-api";
        }
        String host = mailHost(env);
        if (host.contains("brevo")) {
            return "brevo";
        }
        return host.isEmpty() || isCaptureHost(host) ? "capture" : "other";
    }

    static boolean r2Enabled(Environment env) {
        return Boolean.parseBoolean(env.getProperty("app.cloudflare-r2.enabled", "false"));
    }

    static String r2Bucket(Environment env) {
        return r2Enabled(env) ? env.getProperty("app.cloudflare-r2.bucket", "") : "off";
    }

    /** Staging capture hosts: loopback, exactly {@code mailpit}, or a Railway private-network host. Input is normalized by {@link #mailHost}. */
    private static boolean isCaptureHost(String host) {
        return (!host.isEmpty() && isLoopback(host)) || host.equals("mailpit") || host.endsWith(".railway.internal");
    }

    private static boolean isLoopback(String host) {
        return host.isEmpty() || host.equals("localhost") || host.startsWith("127.")
                || host.equals("::1") || host.equals("[::1]") || host.equals("0.0.0.0");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
