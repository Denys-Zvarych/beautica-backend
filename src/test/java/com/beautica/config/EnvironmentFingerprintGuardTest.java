package com.beautica.config;

import java.util.Map;
import com.beautica.support.TestSecrets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("EnvironmentFingerprintGuard — Phase 368 D2 / audit cycle 1")
class EnvironmentFingerprintGuardTest {

    private static final String SECRET = "tok-S3cr3t-value-9xQ";
    private static final String VALID_KEY = TestSecrets.INTERNAL_API_KEY;
    /** Cloudflare's published always-pass TEST secret. */
    private static final String TURNSTILE_TEST_SECRET = "1x0000000000000000000000000000000AA";
    private static final String TURNSTILE_SITEVERIFY_URL = "https://challenges.cloudflare.com/turnstile/v0/siteverify";
    /** Shape of a real secret (never a real one): 35 chars, not a test key. */
    private static final String TURNSTILE_REAL_SECRET = "0x4AAAAAAAfixtureNotARealSecretZZ9";

    private static MockEnvironment stagingEnv() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("RAILWAY_ENVIRONMENT_NAME", "staging")
                .withProperty("app.cloudflare-r2.enabled", "true")
                .withProperty("app.cloudflare-r2.bucket", "beautica-media-staging")
                .withProperty("app.cloudflare-r2-private.bucket", "beautica-notes-staging")
                .withProperty("app.cloudflare-r2-private.access-key-id", "AKIASTAGINGPRIVATE")
                .withProperty("app.cloudflare-r2-private.secret-access-key", "staging-private-secret-value")
                .withProperty("spring.mail.host", "mailpit.railway.internal")
                .withProperty("app.public-base-url", "https://api.staging.beautica.test")
                .withProperty("app.frontend.base-url", "https://example.invalid")
                .withProperty("app.cloudflare-r2.public-url", "https://media.staging.beautica.test")
                .withProperty("app.support.email", "support@test.invalid")
                .withProperty("app.internal-api-key", VALID_KEY)
                // Phase 382: the staging overlay turns Turnstile on with Cloudflare's always-pass test secret.
                .withProperty("app.turnstile.enabled", "true")
                .withProperty("app.turnstile.secret-key", TURNSTILE_TEST_SECRET);
        env.setActiveProfiles("prod", "staging");
        return env;
    }

    private static MockEnvironment prodEnv() {
        return prodEnvWithoutAdminEmail().withProperty("ADMIN_EMAIL", "admin@beautica.ua");
    }

    private static MockEnvironment prodEnvWithoutAdminEmail() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("RAILWAY_ENVIRONMENT_NAME", "production")
                .withProperty("app.cloudflare-r2.enabled", "true")
                .withProperty("app.cloudflare-r2.bucket", "beautica-media-prod")
                .withProperty("app.cloudflare-r2-private.bucket", "beautica-notes-prod")
                .withProperty("app.cloudflare-r2-private.access-key-id", "AKIAPRODPRIVATE")
                .withProperty("app.cloudflare-r2-private.secret-access-key", "prod-private-secret-value")
                .withProperty("spring.mail.host", "smtp-relay.brevo.com")
                .withProperty("app.public-base-url", "https://api.beautica.ua")
                .withProperty("app.frontend.base-url", "https://app.beautica.ua")
                .withProperty("app.cloudflare-r2.public-url", "https://media.beautica.ua")
                .withProperty("app.support.email", "help@beautica.ua")
                .withProperty("app.internal-api-key", VALID_KEY)
                .withProperty("sentry.dsn", EU_DSN)
                .withProperty("TURBOSMS_TOKEN", "turbosms-fixture-token")
                .withProperty("spring.mail.username", "brevo-login")
                .withProperty("spring.mail.password", "brevo-key")
                // Phase 374: prod must resolve the Brevo HTTPS API transport with its key and hosted logo.
                .withProperty("app.mail.transport", "brevo-api")
                .withProperty("app.mail.brevo-api.api-key", "xkeysib-guard-fixture")
                .withProperty("app.mail.brevo-api.base-url", "https://api.brevo.com")
                .withProperty("app.mail.logo-url", "https://beautica.app/email/logo.png")
                // Phase 382: prod must run Turnstile with a real (non-test) secret.
                .withProperty("app.turnstile.enabled", "true")
                .withProperty("app.turnstile.secret-key", TURNSTILE_REAL_SECRET)
                .withProperty("app.turnstile.siteverify-url", TURNSTILE_SITEVERIFY_URL)
                // Phase 401 audit-fix: prod pins both widget actions (prod-turnstile-action).
                .withProperty("app.turnstile.expected-action", "otp_send")
                .withProperty("app.turnstile.review-expected-action", "review_submit");
        env.setActiveProfiles("prod");
        return env;
    }

    private static void run(MockEnvironment env, DeployEnvironment environment, SmsMode mode) {
        env.setProperty("beautica.environment", environment.name());
        env.setProperty("beautica.sms.mode", mode.name());
        EnvironmentFingerprintGuard.verify(env);
    }

    @Test
    @DisplayName("staging + Railway staging + bucket -staging + no Brevo/Turbosms + capture — passes")
    void should_pass_when_stagingIsFullyConsistent() {
        assertThatCode(() -> run(stagingEnv(), DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod with prod-shaped properties — passes (Railway name production maps to prod)")
    void should_pass_when_prodIsFullyConsistent() {
        assertThatCode(() -> run(prodEnv(), DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    private static void runOnJava(MockEnvironment env, DeployEnvironment environment, SmsMode mode, int javaFeature) {
        env.setProperty("beautica.environment", environment.name());
        env.setProperty("beautica.sms.mode", mode.name());
        EnvironmentFingerprintGuard.verify(env,
                org.apache.commons.logging.LogFactory.getLog(EnvironmentFingerprintGuard.class), javaFeature);
    }

    @Test
    @DisplayName("phase 753: virtual threads on below Java 24 are refused in prod and staging")
    void should_fail_when_virtualThreadsOnBelowJava24() {
        for (int javaFeature : new int[] {21, 23}) {
            MockEnvironment prod = prodEnv().withProperty("spring.threads.virtual.enabled", "true");
            MockEnvironment staging = stagingEnv().withProperty("spring.threads.virtual.enabled", "true");

            assertThatThrownBy(() -> runOnJava(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS, javaFeature))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("rule virtual-threads-java");
            assertThatThrownBy(() -> runOnJava(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE, javaFeature))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("rule virtual-threads-java");
        }
    }

    @Test
    @DisplayName("phase 753: a value that is not a boolean is refused (fails closed)")
    void should_fail_when_virtualThreadsValueCannotBeBound() {
        MockEnvironment prod = prodEnv().withProperty("spring.threads.virtual.enabled", "maybe");

        assertThatThrownBy(() -> runOnJava(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS, 21))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("rule virtual-threads-java");
    }

    @Test
    @DisplayName("phase 753: the start-up entry point judges by the running Java version")
    void should_fail_when_virtualThreadsOnAndRunningJavaPins() {
        org.junit.jupiter.api.Assumptions.assumeTrue(Runtime.version().feature() < 24);
        MockEnvironment prod = prodEnv().withProperty("spring.threads.virtual.enabled", "true");

        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("rule virtual-threads-java");
    }

    @Test
    @DisplayName("phase 753: allowed on Java 24, when false or absent, and locally")
    void should_pass_when_virtualThreadsOnJava24OrOffOrLocal() {
        MockEnvironment java24 = prodEnv().withProperty("spring.threads.virtual.enabled", "true");
        MockEnvironment off = prodEnv().withProperty("spring.threads.virtual.enabled", "false");
        MockEnvironment absent = stagingEnv();
        MockEnvironment local = new MockEnvironment().withProperty("spring.threads.virtual.enabled", "true");

        assertThatCode(() -> runOnJava(java24, DeployEnvironment.PROD, SmsMode.TURBOSMS, 24))
                .doesNotThrowAnyException();
        assertThatCode(() -> runOnJava(off, DeployEnvironment.PROD, SmsMode.TURBOSMS, 21))
                .doesNotThrowAnyException();
        assertThatCode(() -> runOnJava(absent, DeployEnvironment.STAGING, SmsMode.CAPTURE, 21))
                .doesNotThrowAnyException();
        assertThatCode(() -> runOnJava(local, DeployEnvironment.LOCAL, SmsMode.CAPTURE, 21))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 409: app.guest-pii-retention.enabled=false fails in staging and prod, passes in local")
    void should_fail_when_retentionJobDisabledOutsideLocal() {
        MockEnvironment staging = stagingEnv().withProperty("app.guest-pii-retention.enabled", "false");
        MockEnvironment prod = prodEnv().withProperty("app.guest-pii-retention.enabled", "false");
        MockEnvironment local = new MockEnvironment().withProperty("app.guest-pii-retention.enabled", "false");

        assertThatThrownBy(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("retention-jobs-enabled");
        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("retention-jobs-enabled");
        assertThatCode(() -> run(local, DeployEnvironment.LOCAL, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 409: an active test profile (drops TelegramLinkTokenPurgeJob) fails in prod")
    void should_fail_when_testProfileActiveInProd() {
        MockEnvironment prod = prodEnv();
        prod.setActiveProfiles("prod", "test");

        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("test profile must not be active");
    }

    @Test
    @DisplayName("phase 409: an active test profile (drops TelegramLinkTokenPurgeJob) fails in staging too")
    void should_fail_when_testProfileActiveInStaging() {
        MockEnvironment staging = stagingEnv();
        staging.setActiveProfiles("prod", "staging", "test");

        assertThatThrownBy(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule retention-jobs-enabled")
                .hasMessageContaining("test profile must not be active");
    }

    @ParameterizedTest(name = "app.guest-pii-retention.enabled=''{0}'' fails in prod")
    @CsvSource({"no", "0", "off", "yes", "flase"})
    @DisplayName("phase 409: anything but a literal true for app.guest-pii-retention.enabled fails closed in prod")
    void should_failClosed_when_retentionFlagIsNotLiteralTrue(String value) {
        MockEnvironment prod = prodEnv().withProperty("app.guest-pii-retention.enabled", value);

        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule retention-jobs-enabled")
                .hasMessageContaining("app.guest-pii-retention.enabled must be true");
    }

    @ParameterizedTest(name = "app.guest-pii-retention.enabled=''{0}'' passes in prod")
    @CsvSource({"true", "TRUE", "' true '"})
    @DisplayName("phase 409: a literal true (any case, padded) for app.guest-pii-retention.enabled passes in prod")
    void should_pass_when_retentionFlagIsLiteralTrue(String value) {
        MockEnvironment prod = prodEnv().withProperty("app.guest-pii-retention.enabled", value);

        assertThatCode(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 409: a genuinely local run may use the test profile (the retention-jobs rule is deploy-only)")
    void should_pass_when_testProfileActiveLocally() {
        MockEnvironment local = new MockEnvironment();
        local.setActiveProfiles("test");

        assertThatCode(() -> run(local, DeployEnvironment.LOCAL, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("staging with TURBOSMS_TOKEN set — fails naming TURBOSMS_TOKEN, message carries no value")
    void should_failNamingTheVariable_when_stagingHasTurbosmsToken() {
        MockEnvironment env = stagingEnv().withProperty("TURBOSMS_TOKEN", SECRET)
                .withProperty("app.sms.turbosms.token", SECRET);

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TURBOSMS_TOKEN")
                .hasMessageContaining("staging-turbosms-token-blank")
                .message().doesNotContain(SECRET);
    }

    @Test
    @DisplayName("staging with BREVO_SMTP_KEY set — fails naming BREVO_SMTP_KEY, no value")
    void should_fail_when_stagingHasBrevoKey() {
        MockEnvironment env = stagingEnv().withProperty("BREVO_SMTP_KEY", SECRET);

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("BREVO_SMTP_KEY").message().doesNotContain(SECRET);
    }

    @Test
    @DisplayName("staging with a Brevo mail host — fails")
    void should_fail_when_stagingMailHostIsBrevo() {
        MockEnvironment env = stagingEnv().withProperty("spring.mail.host", "smtp-relay.brevo.com");

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("staging-mail-host").hasMessageContaining("spring.mail.host")
                .message().doesNotContain("smtp-relay");
    }

    @Test
    @DisplayName("staging with sms.mode=turbosms — fails")
    void should_fail_when_stagingSmsModeIsNotCapture() {
        assertThatThrownBy(() -> run(stagingEnv(), DeployEnvironment.STAGING, SmsMode.TURBOSMS))
                .hasMessageContaining("staging-sms-mode").hasMessageContaining("beautica.sms.mode");
    }

    @Test
    @DisplayName("prod with bucket beautica-media-staging — fails naming the bucket property, no value")
    void should_fail_when_prodUsesStagingBucket() {
        MockEnvironment env = prodEnv().withProperty("app.cloudflare-r2.bucket", "beautica-media-staging");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("r2-bucket-name").hasMessageContaining("app.cloudflare-r2.bucket")
                .message().doesNotContain("beautica-media-staging");
    }

    @Test
    @DisplayName("R2 disabled — allowed in staging, a violation in prod")
    void should_allowDisabledR2InStagingButNotProd() {
        MockEnvironment staging = stagingEnv().withProperty("app.cloudflare-r2.enabled", "false")
                .withProperty("app.cloudflare-r2.bucket", "anything");
        MockEnvironment prod = prodEnv().withProperty("app.cloudflare-r2.enabled", "false");

        assertThatCode(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("prod-r2-enabled");
    }

    @Test
    @DisplayName("bucket must be the exact name — suffix-only lookalikes fail in both environments")
    void should_requireExactBucketName() {
        for (String bucket : new String[]{"evil-beautica-media-staging", "beautica-media-staging-x", "x-prod"}) {
            assertThatThrownBy(() -> run(stagingEnv().withProperty("app.cloudflare-r2.bucket", bucket),
                    DeployEnvironment.STAGING, SmsMode.CAPTURE)).as(bucket).hasMessageContaining("r2-bucket-name");
        }
        assertThatThrownBy(() -> run(prodEnv().withProperty("app.cloudflare-r2.bucket", "evil-beautica-media-prod"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).hasMessageContaining("r2-bucket-name");
    }

    @Test
    @DisplayName("phase 622: staging private bucket without 'staging' in its name — fails naming the rule and the property, no value")
    void should_fail_when_stagingPrivateBucketIsNotAStagingName() {
        for (String bucket : new String[]{"beautica-notes-prod", "beautica-notes", "beautica-notes-staging-prod", ""}) {
            MockEnvironment env = stagingEnv().withProperty("app.cloudflare-r2-private.bucket", bucket);

            assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE)).as("bucket=[%s]", bucket)
                    .hasMessageContaining("r2-private-bucket-name")
                    .hasMessageContaining("app.cloudflare-r2-private.bucket");
        }
    }

    @Test
    @DisplayName("phase 622: prod private bucket that does not end in -prod (staging name, lookalike, unset) — fails")
    void should_fail_when_prodPrivateBucketIsNotAProdName() {
        for (String bucket : new String[]{"beautica-notes-staging", "beautica-notes-prod-x", "x-beautica-notes-prod", "beautica-notes", ""}) {
            MockEnvironment env = prodEnv().withProperty("app.cloudflare-r2-private.bucket", bucket);

            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).as("bucket=[%s]", bucket)
                    .hasMessageContaining("r2-private-bucket-name");
        }
    }

    @Test
    @DisplayName("phase 622: private access key id equal to the public one — fails in both environments, without echoing it")
    void should_fail_when_privateAccessKeyIdEqualsPublicAccessKeyId() {
        MockEnvironment staging = stagingEnv().withProperty("app.cloudflare-r2.access-key-id", "AKIASHAREDKEY")
                .withProperty("app.cloudflare-r2-private.access-key-id", "AKIASHAREDKEY");
        MockEnvironment prod = prodEnv().withProperty("app.cloudflare-r2.access-key-id", "AKIASHAREDKEY")
                .withProperty("app.cloudflare-r2-private.access-key-id", "AKIASHAREDKEY");

        assertThatThrownBy(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("r2-private-token-distinct").hasMessageNotContaining("AKIASHAREDKEY");
        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("r2-private-token-distinct").hasMessageNotContaining("AKIASHAREDKEY");
    }

    @Test
    @DisplayName("phase 622: distinct private and public access key ids pass the token rule")
    void should_pass_when_privateAccessKeyIdDiffersFromPublic() {
        MockEnvironment staging = stagingEnv().withProperty("app.cloudflare-r2.access-key-id", "AKIAPUBLIC")
                .withProperty("app.cloudflare-r2-private.access-key-id", "AKIAPRIVATE");

        run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE);
    }

    @Test
    @DisplayName("phase 622: private bucket equal to the public media bucket — fails in both environments, without echoing the name")
    void should_fail_when_privateBucketEqualsPublicBucket() {
        MockEnvironment staging = stagingEnv().withProperty("app.cloudflare-r2.bucket", "beautica-media-staging")
                .withProperty("app.cloudflare-r2-private.bucket", "beautica-media-staging");
        MockEnvironment prod = prodEnv().withProperty("app.cloudflare-r2-private.bucket", "beautica-media-prod");

        assertThatThrownBy(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("r2-private-bucket-name").hasMessageContaining("differ from app.cloudflare-r2.bucket")
                .message().doesNotContain("beautica-media-staging");
        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("r2-private-bucket-name").message().doesNotContain("beautica-media-prod");
    }

    @Test
    @DisplayName("phase 622 D7: staging without private credentials (private storage disabled) boots with the default bucket name")
    void should_skipPrivateBucketRule_when_stagingPrivateCredentialsMissing() {
        MockEnvironment staging = stagingEnv().withProperty("app.cloudflare-r2-private.access-key-id", "")
                .withProperty("app.cloudflare-r2-private.secret-access-key", "")
                .withProperty("app.cloudflare-r2-private.bucket", "beautica-notes");

        assertThatCode(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 622 D7: prod without private credentials still fails the private-bucket rule when the bucket is wrong")
    void should_stillCheckPrivateBucket_when_prodPrivateCredentialsMissing() {
        MockEnvironment prod = prodEnv().withProperty("app.cloudflare-r2-private.bucket", "beautica-notes");

        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("r2-private-bucket-name");
    }

    @Test
    @DisplayName("phase 622: prod environment without private credentials (either one blank) — fails prod-r2-private-credentials, no values")
    void should_fail_when_prodPrivateCredentialsBlank() {
        for (String key : new String[]{"access-key-id", "secret-access-key"}) {
            MockEnvironment env = prodEnv().withProperty("app.cloudflare-r2-private." + key, "");

            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).as("blank=%s", key)
                    .hasMessageContaining("prod-r2-private-credentials")
                    .hasMessageNotContaining("AKIAPRODPRIVATE").hasMessageNotContaining("prod-private-secret-value");
        }
    }

    @Test
    @DisplayName("phase 622: exact private bucket names with credentials pass in staging and prod")
    void should_pass_when_privateBucketNamesAreExact() {
        assertThatCode(() -> run(stagingEnv(), DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
        assertThatCode(() -> run(prodEnv(), DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 622: staging private bucket lookalike beautica-notes-staging-prod — fails")
    void should_fail_when_stagingPrivateBucketIsStagingProdLookalike() {
        MockEnvironment env = stagingEnv().withProperty("app.cloudflare-r2-private.bucket", "beautica-notes-staging-prod");

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("r2-private-bucket-name");
    }

    @Test
    @DisplayName("phase 622: the private-bucket rule only runs while R2 is enabled (staging with R2 off passes)")
    void should_skipPrivateBucketRule_when_r2Disabled() {
        MockEnvironment staging = stagingEnv().withProperty("app.cloudflare-r2.enabled", "false")
                .withProperty("app.cloudflare-r2-private.bucket", "");

        assertThatCode(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod with Railway env staging — fails")
    void should_fail_when_prodRunsInRailwayStaging() {
        MockEnvironment env = prodEnv().withProperty("RAILWAY_ENVIRONMENT_NAME", "staging");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("railway-environment-name").hasMessageContaining("RAILWAY_ENVIRONMENT_NAME");
    }

    @Test
    @DisplayName("staging with Railway env production — fails")
    void should_fail_when_stagingRunsInRailwayProduction() {
        MockEnvironment env = stagingEnv().withProperty("RAILWAY_ENVIRONMENT_NAME", "production");

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("railway-environment-name");
    }

    @Test
    @DisplayName("prod with sms.mode=capture — fails")
    void should_fail_when_prodSmsModeIsCapture() {
        assertThatThrownBy(() -> run(prodEnv(), DeployEnvironment.PROD, SmsMode.CAPTURE))
                .hasMessageContaining("prod-sms-mode");
    }

    @Test
    @DisplayName("prod with a mailpit or loopback mail host — fails")
    void should_fail_when_prodMailHostIsCaptureShaped() {
        for (String host : new String[]{"mailpit.railway.internal", "localhost", "127.0.0.1"}) {
            MockEnvironment env = prodEnv().withProperty("spring.mail.host", host);

            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .as("host=%s", host).hasMessageContaining("prod-mail-host");
        }
    }

    @Test
    @DisplayName("Railway var absent — rule 1 skipped, the other rules still apply")
    void should_skipRailwayRuleButKeepOthers_when_railwayVarAbsent() {
        MockEnvironment noRailway = new MockEnvironment()
                .withProperty("spring.mail.host", "mailpit.railway.internal")
                .withProperty("app.public-base-url", "https://api.staging.beautica.test")
                .withProperty("app.frontend.base-url", "https://example.invalid")
                .withProperty("app.support.email", "support@test.invalid")
                .withProperty("app.internal-api-key", VALID_KEY)
                .withProperty("app.turnstile.enabled", "true")
                .withProperty("app.turnstile.secret-key", TURNSTILE_TEST_SECRET);
        noRailway.setActiveProfiles("prod", "staging");

        assertThatCode(() -> run(noRailway, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
        assertThatThrownBy(() -> run(noRailway.withProperty("TURBOSMS_TOKEN", SECRET),
                DeployEnvironment.STAGING, SmsMode.CAPTURE)).hasMessageContaining("TURBOSMS_TOKEN");
    }

    @Test
    @DisplayName("genuinely local (LOCAL, no prod/staging profile, no Railway var) is skipped")
    void should_skip_when_environmentIsLocal() {
        MockEnvironment env = new MockEnvironment().withProperty("TURBOSMS_TOKEN", SECRET)
                .withProperty("spring.mail.host", "smtp-relay.brevo.com");

        assertThatCode(() -> run(env, DeployEnvironment.LOCAL, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod or staging profile with environment LOCAL (BEAUTICA_ENVIRONMENT=local) — fails")
    void should_fail_when_prodOrStagingProfileButEnvironmentLocal() {
        assertThatThrownBy(() -> run(prodEnv(), DeployEnvironment.LOCAL, SmsMode.TURBOSMS))
                .hasMessageContaining("profile-environment");
        assertThatThrownBy(() -> run(stagingEnv(), DeployEnvironment.LOCAL, SmsMode.CAPTURE))
                .hasMessageContaining("profile-environment");
    }

    @Test
    @DisplayName("prod,local profile pair with environment LOCAL still triggers the guard")
    void should_notSkip_when_prodAndLocalProfilesCombined() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod", "local");

        assertThatThrownBy(() -> run(env, DeployEnvironment.LOCAL, SmsMode.TURBOSMS))
                .hasMessageContaining("profile-environment");
    }

    @Test
    @DisplayName("staging profile with environment not STAGING — fails")
    void should_fail_when_stagingProfileButEnvironmentProd() {
        assertThatThrownBy(() -> run(stagingEnv(), DeployEnvironment.PROD, SmsMode.CAPTURE))
                .hasMessageContaining("profile-environment");
    }

    @Test
    @DisplayName("prod profile without staging and environment not PROD — fails")
    void should_fail_when_prodProfileButEnvironmentStaging() {
        assertThatThrownBy(() -> run(prodEnv(), DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("profile-environment");
    }

    @Test
    @DisplayName("RAILWAY_ENVIRONMENT_NAME set — the guard is never skipped, even for LOCAL with no profiles")
    void should_neverSkip_when_railwayVarSet() {
        MockEnvironment env = new MockEnvironment().withProperty("RAILWAY_ENVIRONMENT_NAME", "LOCAL");

        assertThatThrownBy(() -> run(env, DeployEnvironment.LOCAL, SmsMode.TURBOSMS))
                .hasMessageContaining("railway-environment-name");
    }

    @Test
    @DisplayName("relaxed binding: beautica.environment=local (lower case) is honoured and cross-checked")
    void should_bindEnvironmentRelaxed() {
        MockEnvironment env = prodEnv().withProperty("beautica.environment", "local");

        assertThatThrownBy(() -> EnvironmentFingerprintGuard.verify(env))
                .hasMessageContaining("profile-environment");
    }

    @Test
    @DisplayName("staging mail host is an allowlist: loopback, exact mailpit, *.railway.internal pass; anything else fails")
    void should_allowlistStagingMailHost() {
        for (String host : new String[]{"localhost", "127.0.0.1", "mailpit", "mailpit.railway.internal", "smtp.railway.internal",
                "MAILPIT.RAILWAY.INTERNAL."}) {
            assertThatCode(() -> run(stagingEnv().withProperty("spring.mail.host", host),
                    DeployEnvironment.STAGING, SmsMode.CAPTURE)).as(host).doesNotThrowAnyException();
        }
        for (String host : new String[]{"smtp.sendgrid.net", "smtp.gmail.com", "", "example.com", "mailpit.evil.com", "mailpit.railway.internal.evil.com"}) {
            assertThatThrownBy(() -> run(stagingEnv().withProperty("spring.mail.host", host),
                    DeployEnvironment.STAGING, SmsMode.CAPTURE)).as("host=%s", host).hasMessageContaining("staging-mail-host");
        }
    }

    @Test
    @DisplayName("several violations are reported together")
    void should_reportAllViolations_when_multipleRulesBroken() {
        MockEnvironment env = stagingEnv().withProperty("TURBOSMS_TOKEN", SECRET);

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.TURBOSMS))
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("staging-turbosms-token-blank").contains("staging-sms-mode"));
    }

    // ---- link-building base URLs (fail closed) ----

    private static void assertStagingPublicUrlRejected(String value, String rule) {
        MockEnvironment env = stagingEnv();
        if (value == null) {
            env = new MockEnvironment().withProperty("RAILWAY_ENVIRONMENT_NAME", "staging")
                    .withProperty("spring.mail.host", "mailpit.railway.internal")
                    .withProperty("app.frontend.base-url", "https://example.invalid");
            env.setActiveProfiles("prod", "staging");
        } else {
            env.setProperty("app.public-base-url", value);
        }
        MockEnvironment finalEnv = env;
        assertThatThrownBy(() -> run(finalEnv, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .as("value=%s", value).hasMessageContaining(rule).hasMessageContaining("app.public-base-url")
                .message().satisfies(m -> {
                    if (value != null) {
                        assertThat(m).doesNotContain(value);
                    }
                });
    }

    @Test
    @DisplayName("public-base-url unset — fails")
    void should_fail_when_publicBaseUrlUnset() {
        assertStagingPublicUrlRejected(null, "public-base-url-https");
        assertStagingPublicUrlRejected("  ", "public-base-url-https");
    }

    @Test
    @DisplayName("public-base-url http, loopback or internal host — fails")
    void should_fail_when_publicBaseUrlNotHttpsOrInternal() {
        for (String v : new String[]{"http://api.staging.beautica.test", "https://localhost:8080",
                "https://127.0.0.1", "https://[::1]", "https://0.0.0.0", "https://10.0.2.2",
                "https://x.localhost", "https://backend.railway.internal", "not a url", "https://"}) {
            assertStagingPublicUrlRejected(v, "public-base-url-https");
        }
    }

    @Test
    @DisplayName("public-base-url trailing slash, query or fragment — fails")
    void should_fail_when_publicBaseUrlHasBadShape() {
        for (String v : new String[]{"https://api.staging.beautica.test/", "https://api.staging.beautica.test?x=1",
                "https://api.staging.beautica.test#f"}) {
            assertStagingPublicUrlRejected(v, "public-base-url-shape");
        }
    }

    @Test
    @DisplayName("staging public-base-url host without 'staging' — fails")
    void should_fail_when_stagingPublicHostLacksStaging() {
        assertStagingPublicUrlRejected("https://api.beautica.test", "staging-public-base-url-name");
    }

    @Test
    @DisplayName("prod link URL host containing staging or ending .invalid — fails")
    void should_fail_when_prodLinkUrlIsStagingOrInvalid() {
        assertThatThrownBy(() -> run(prodEnv().withProperty("app.public-base-url", "https://api.staging.beautica.test"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).hasMessageContaining("prod-public-base-url-host");
        assertThatThrownBy(() -> run(prodEnv().withProperty("app.frontend.base-url", "https://example.invalid"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).hasMessageContaining("prod-frontend-base-url-host");
        assertThatThrownBy(() -> run(prodEnv().withProperty("app.frontend.base-url", "https://staging.beautica.test"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).hasMessageContaining("prod-frontend-base-url-host");
    }

    @Test
    @DisplayName("prod frontend URL http or loopback — fails with the frontend rule")
    void should_fail_when_prodFrontendUrlNotHttps() {
        assertThatThrownBy(() -> run(prodEnv().withProperty("app.frontend.base-url", "http://localhost:3000"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).hasMessageContaining("frontend-base-url-https")
                .hasMessageContaining("app.frontend.base-url");
    }

    @Test
    @DisplayName("staging frontend example.invalid is accepted (rules 1-3 only), but staging frontend http is not")
    void should_acceptInvalidFrontend_inStaging() {
        assertThatCode(() -> run(stagingEnv().withProperty("app.frontend.base-url", "https://example.invalid"),
                DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
        assertThatThrownBy(() -> run(stagingEnv().withProperty("app.frontend.base-url", "http://example.invalid"),
                DeployEnvironment.STAGING, SmsMode.CAPTURE)).hasMessageContaining("frontend-base-url-https");
    }

    @Test
    @DisplayName("R2 public URL http or loopback — fails; unset while R2 enabled — fails; R2 off — not checked")
    void should_fail_when_r2PublicUrlNotHttps() {
        for (String v : new String[]{"http://media.beautica.test", "https://localhost"}) {
            assertThatThrownBy(() -> run(prodEnv().withProperty("app.cloudflare-r2.public-url", v),
                    DeployEnvironment.PROD, SmsMode.TURBOSMS)).as(v).hasMessageContaining("r2-public-url-https");
        }
        assertThatThrownBy(() -> run(prodEnv().withProperty("app.cloudflare-r2.public-url", ""),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).hasMessageContaining("r2-public-url-https");
        assertThatCode(() -> run(stagingEnv().withProperty("app.cloudflare-r2.enabled", "false")
                        .withProperty("app.cloudflare-r2.public-url", ""),
                DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("local profile is unaffected by link URL rules")
    void should_notCheckLinkUrls_when_local() {
        MockEnvironment env = new MockEnvironment().withProperty("app.public-base-url", "http://localhost:8080")
                .withProperty("app.frontend.base-url", "http://localhost:3000");

        assertThatCode(() -> run(env, DeployEnvironment.LOCAL, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod support email blank, without @ or ending .invalid — fails, no value in message")
    void should_fail_when_prodSupportEmailInvalid() {
        for (String v : new String[]{"", "   ", "support-at-example.com", "support@test.invalid"}) {
            assertThatThrownBy(() -> run(prodEnv().withProperty("app.support.email", v),
                    DeployEnvironment.PROD, SmsMode.TURBOSMS)).as("value=%s", v)
                    .hasMessageContaining("prod-support-email").hasMessageContaining("app.support.email")
                    .message().satisfies(m -> assertThat(m).doesNotContain("support-at").doesNotContain("test.invalid"));
        }
    }

    @Test
    @DisplayName("staging support email blank or a real domain — fails; .invalid passes")
    void should_failStagingSupportEmail_when_blankOrRealDomain() {
        for (String v : new String[]{"", "support@example.com"}) {
            assertThatThrownBy(() -> run(stagingEnv().withProperty("app.support.email", v),
                    DeployEnvironment.STAGING, SmsMode.CAPTURE)).as("value=%s", v)
                    .hasMessageContaining("staging-support-email").message().doesNotContain("example.com");
        }
        assertThatCode(() -> run(stagingEnv().withProperty("app.support.email", "support@test.invalid"),
                DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
        assertThatCode(() -> run(prodEnv().withProperty("app.support.email", "help@beautica.ua"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    // ---- hardening (audit cycle 1) ----

    @Test
    @DisplayName("public-base-url numeric / mapped / private IP literal or single-label host — fails")
    void should_fail_when_publicBaseUrlIsNumericOrMappedLoopback() {
        for (String v : new String[]{"https://2130706433", "https://0177.0.0.1", "https://0x7f.1", "https://0",
                "https://[::ffff:127.0.0.1]", "https://[0:0:0:0:0:0:0:1]", "https://10.1.2.3", "https://192.168.1.5",
                "https://172.16.0.9", "https://169.254.169.254", "https://staging", "https://api"}) {
            assertStagingPublicUrlRejected(v, "public-base-url-https");
        }
    }

    @Test
    @DisplayName("link URL with userinfo — fails with the userinfo rule, value not echoed")
    void should_fail_when_linkUrlHasUserInfo() {
        assertThatThrownBy(() -> run(prodEnv().withProperty("app.public-base-url", "https://user:secret@api.beautica.ua"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).hasMessageContaining("public-base-url-userinfo")
                .message().satisfies(m -> assertThat(m).doesNotContain("secret"));
        assertThatThrownBy(() -> run(prodEnv().withProperty("app.frontend.base-url", "https://a@app.beautica.ua"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).hasMessageContaining("frontend-base-url-userinfo");
    }

    @Test
    @DisplayName("link URL with surrounding whitespace, and frontend query/fragment/trailing slash — fails the shape rule")
    void should_fail_when_linkUrlHasWhitespaceOrBadShape() {
        for (String v : new String[]{" https://api.beautica.ua", "https://api.beautica.ua ", "https://api.beautica.ua\n"}) {
            assertThatThrownBy(() -> run(prodEnv().withProperty("app.public-base-url", v),
                    DeployEnvironment.PROD, SmsMode.TURBOSMS)).as("value=[%s]", v)
                    .hasMessageContaining("public-base-url-shape");
        }
        for (String v : new String[]{"https://app.beautica.ua/", "https://app.beautica.ua?x=1", "https://app.beautica.ua#f",
                " https://app.beautica.ua"}) {
            assertThatThrownBy(() -> run(prodEnv().withProperty("app.frontend.base-url", v),
                    DeployEnvironment.PROD, SmsMode.TURBOSMS)).as("value=[%s]", v)
                    .hasMessageContaining("frontend-base-url-shape");
        }
    }

    @Test
    @DisplayName("uppercase scheme or host and trailing-dot localhost are normalised, not a bypass")
    void should_normaliseCaseAndTrailingDot_when_checkingLinkUrls() {
        assertStagingPublicUrlRejected("HTTPS://LOCALHOST:8080", "public-base-url-https");
        assertStagingPublicUrlRejected("https://localhost.", "public-base-url-https");
        assertStagingPublicUrlRejected("HTTP://API.STAGING.BEAUTICA.TEST", "public-base-url-https");
        assertThatCode(() -> run(stagingEnv().withProperty("app.public-base-url", "HTTPS://API.STAGING.BEAUTICA.TEST"),
                DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
        assertThatThrownBy(() -> run(prodEnv().withProperty("app.public-base-url", "https://API.STAGING.beautica.test"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).hasMessageContaining("prod-public-base-url-host");
    }

    @Test
    @DisplayName("staging public host must carry a whole 'staging' DNS label (staging, staging-*, *-staging)")
    void should_matchWholeStagingLabel_when_checkingStagingPublicHost() {
        for (String ok : new String[]{"https://api.staging.beautica.test", "https://staging.beautica.test",
                "https://staging-api.beautica.test", "https://beautica-backend-staging.up.railway.app"}) {
            assertThatCode(() -> run(stagingEnv().withProperty("app.public-base-url", ok),
                    DeployEnvironment.STAGING, SmsMode.CAPTURE)).as(ok).doesNotThrowAnyException();
        }
        for (String bad : new String[]{"https://notstaging-x.com", "https://stagingx.other-tld.com",
                "https://mystaging.beautica.test", "https://api.beautica.test"}) {
            assertStagingPublicUrlRejected(bad, "staging-public-base-url-name");
        }
    }

    @Test
    @DisplayName("prod support email: malformed, trailing-dot reserved domains, @-less — fails; no value echoed")
    void should_fail_when_prodSupportEmailMalformedOrReserved() {
        for (String v : new String[]{"@", "a@", "a@localhost", "a@b.invalid.", "a@b.test", "a@b.example", "a@b.localhost",
                "a b@c.com", "a@@c.com"}) {
            assertThatThrownBy(() -> run(prodEnv().withProperty("app.support.email", v),
                    DeployEnvironment.PROD, SmsMode.TURBOSMS)).as("value=%s", v)
                    .hasMessageContaining("prod-support-email");
        }
        assertThatCode(() -> run(prodEnv().withProperty("app.support.email", "Help@Beautica.UA."),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("staging support email without @ or malformed — fails")
    void should_failStagingSupportEmail_when_malformed() {
        for (String v : new String[]{"support.invalid", "@x.invalid", "a@.invalid", "a@localhost"}) {
            assertThatThrownBy(() -> run(stagingEnv().withProperty("app.support.email", v),
                    DeployEnvironment.STAGING, SmsMode.CAPTURE)).as("value=%s", v)
                    .hasMessageContaining("staging-support-email");
        }
        assertThatCode(() -> run(stagingEnv().withProperty("app.support.email", "a@b.invalid."),
                DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod link URL and support email on a placeholder domain — fails for every reserved TLD and example domain")
    void should_fail_when_prodUsesPlaceholderDomains() {
        for (String host : new String[]{"api.beautica.test", "api.beautica.example", "api.beautica.localhost",
                "api.beautica.invalid", "api.beautica.local", "api.beautica.internal", "api.beautica.home.arpa",
                "example.com", "example.net", "example.org", "api.example.com", "a.b.example.org"}) {
            assertThatThrownBy(() -> run(prodEnv().withProperty("app.public-base-url", "https://" + host),
                    DeployEnvironment.PROD, SmsMode.TURBOSMS)).as("public %s", host)
                    .hasMessageContaining("public-base-url");
            assertThatThrownBy(() -> run(prodEnv().withProperty("app.frontend.base-url", "https://" + host),
                    DeployEnvironment.PROD, SmsMode.TURBOSMS)).as("frontend %s", host)
                    .hasMessageContaining("frontend-base-url");
            assertThatThrownBy(() -> run(prodEnv().withProperty("app.support.email", "help@" + host),
                    DeployEnvironment.PROD, SmsMode.TURBOSMS)).as("support %s", host)
                    .hasMessageContaining("prod-support-email");
        }
    }

    @Test
    @DisplayName("prod host merely containing 'example' (notexample.com, example.com.ua) is not a placeholder")
    void should_pass_when_prodHostOnlyResemblesPlaceholder() {
        assertThatCode(() -> run(prodEnv().withProperty("app.frontend.base-url", "https://notexample.com")
                        .withProperty("app.support.email", "help@example.com.ua"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("public-base-url with a path — fails in prod and staging, since it can never match a CORS origin")
    void should_fail_when_publicBaseUrlHasPath() {
        assertThatThrownBy(() -> run(prodEnv().withProperty("app.public-base-url", "https://api.beautica.ua/api"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).hasMessageContaining("public-base-url-path");
        assertStagingPublicUrlRejected("https://api.staging.beautica.test/api", "public-base-url-path");
    }

    // ---- internal-api-key rule (audit-fix cycle 1) ----

    @Test
    @DisplayName("prod with a blank internal API key — fails naming the rule and property")
    void should_fail_when_prodInternalApiKeyBlank() {
        MockEnvironment env = prodEnv().withProperty("app.internal-api-key", "");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("internal-api-key-blank").hasMessageContaining("app.internal-api-key");
    }

    @Test
    @DisplayName("prod with the dev default internal API key — fails, message carries no value")
    void should_fail_when_prodInternalApiKeyIsDevDefault() {
        MockEnvironment env = prodEnv().withProperty("app.internal-api-key", "changeme-dev-only");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("internal-api-key-default")
                .message().doesNotContain("changeme-dev-only");
    }

    @Test
    @DisplayName("prod with an internal API key under 32 chars — fails, message carries no value")
    void should_fail_when_prodInternalApiKeyTooShort() {
        String shortKey = "s".repeat(31);
        MockEnvironment env = prodEnv().withProperty("app.internal-api-key", shortKey);

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("internal-api-key-length").message().doesNotContain(shortKey);
    }

    @Test
    @DisplayName("prod with an unresolvable internal API key placeholder — counts as unset")
    void should_fail_when_prodInternalApiKeyMissing() {
        MockEnvironment env = prodEnv().withProperty("app.internal-api-key", "${INTERNAL_API_KEY_UNSET_FOR_TEST}");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("internal-api-key-blank");
    }

    @Test
    @DisplayName("staging with the dev default internal API key — fails")
    void should_fail_when_stagingInternalApiKeyIsDevDefault() {
        MockEnvironment env = stagingEnv().withProperty("app.internal-api-key", "changeme-dev-only");

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("internal-api-key-default");
    }

    @Test
    @DisplayName("prod with exactly 32 chars — passes")
    void should_pass_when_prodInternalApiKeyIsExactlyMinLength() {
        MockEnvironment env = prodEnv().withProperty("app.internal-api-key", "k".repeat(32));

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    // ---- B501: internal-catalog-key rule (optional; prod and staging) ----

    @Test
    @DisplayName("prod and staging with no catalog key — pass (the key is optional)")
    void should_pass_when_catalogKeyUnset() {
        assertThatCode(() -> run(prodEnv().withProperty("app.internal-catalog-key", ""),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
        assertThatCode(() -> run(stagingEnv().withProperty("app.internal-catalog-key", "${INTERNAL_CATALOG_KEY_UNSET}"),
                DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod with a catalog key under 32 chars — fails, message carries no value")
    void should_fail_when_prodCatalogKeyTooShort() {
        String shortKey = "c".repeat(31);
        MockEnvironment env = prodEnv().withProperty("app.internal-catalog-key", shortKey);

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("internal-catalog-key-length").message().doesNotContain(shortKey);
    }

    @Test
    @DisplayName("prod with the catalog key equal to the master key — fails, message carries no value")
    void should_fail_when_prodCatalogKeyEqualsMasterKey() {
        MockEnvironment env = prodEnv().withProperty("app.internal-catalog-key", " " + VALID_KEY + " ");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("internal-catalog-key-reused").message().doesNotContain(VALID_KEY);
    }

    @Test
    @DisplayName("staging with a short catalog key or one equal to the master key — fails (staging = prod,staging)")
    void should_fail_when_stagingCatalogKeyShortOrReused() {
        MockEnvironment shortKey = stagingEnv().withProperty("app.internal-catalog-key", "c".repeat(31));
        MockEnvironment reused = stagingEnv().withProperty("app.internal-catalog-key", VALID_KEY);

        assertThatThrownBy(() -> run(shortKey, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("internal-catalog-key-length");
        assertThatThrownBy(() -> run(reused, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("internal-catalog-key-reused");
    }

    @Test
    @DisplayName("prod and staging with a distinct 32-char catalog key — pass")
    void should_pass_when_catalogKeyDistinctAndLongEnough() {
        String catalogKey = "c".repeat(32);

        assertThatCode(() -> run(prodEnv().withProperty("app.internal-catalog-key", catalogKey),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
        assertThatCode(() -> run(stagingEnv().withProperty("app.internal-catalog-key", catalogKey),
                DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    // ---- Phase 371, D6: Sentry rules ----------------------------------------------------------------

    private static final String EU_DSN = "https://0123456789abcdef@o42.ingest.de.sentry.io/4500000000000001";
    private static final String US_DSN = "https://0123456789abcdef@o42.ingest.us.sentry.io/4500000000000001";

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "sentry.data-collection.user-info",
            "sentry.data-collection.http-bodies",
            "sentry.dataCollection.userInfo",
            "sentry.datacollection.user-info",
            "SENTRY_DATA_COLLECTION_USER_INFO",
            "SENTRY_DATACOLLECTION_USERINFO"})
    @DisplayName("phase 709: any sentry.data-collection property outside local fails, without echoing the value")
    void should_fail_when_sentryDataCollectionIsSetOutsideLocal(String property) {
        MockEnvironment staging = stagingEnv().withProperty(property, "false");
        MockEnvironment prod = prodEnv().withProperty(property, SECRET);

        assertThatThrownBy(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("rule sentry-data-collection");
        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule sentry-data-collection")
                .hasMessageNotContaining(SECRET);
    }

    @Test
    @DisplayName("phase 709: sentry.data-collection is free in local")
    void should_pass_when_sentryDataCollectionIsSetInLocal() {
        MockEnvironment local = new MockEnvironment().withProperty("sentry.data-collection.user-info", "true");

        assertThatCode(() -> run(local, DeployEnvironment.LOCAL, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    private static MockEnvironment localEnv() {
        return new MockEnvironment();
    }

    @Test
    @DisplayName("sentry-local: LOCAL with sentry.enabled=true and a real DSN — fails, DSN not in message")
    void should_fail_when_localEnablesSentryWithRealDsn() {
        MockEnvironment env = localEnv().withProperty("sentry.enabled", "true").withProperty("sentry.dsn", EU_DSN)
                .withProperty("sentry.environment", "local");

        assertThatThrownBy(() -> run(env, DeployEnvironment.LOCAL, SmsMode.TURBOSMS))
                .hasMessageContaining("rule sentry-local").hasMessageContaining("sentry.enabled")
                .message().doesNotContain("0123456789abcdef").doesNotContain("sentry.io");
    }

    @Test
    @DisplayName("sentry-local: LOCAL with a real DSN but sentry.enabled=false (A3 default) — passes")
    void should_pass_when_localHasRealDsnButSentryDisabled() {
        MockEnvironment env = localEnv().withProperty("sentry.enabled", "false").withProperty("sentry.dsn", EU_DSN);

        assertThatCode(() -> run(env, DeployEnvironment.LOCAL, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("sentry-local: LOCAL (test ITs) enabled with a loopback WireMock DSN — passes")
    void should_pass_when_localEnablesSentryWithLoopbackDsn() {
        MockEnvironment env = localEnv().withProperty("sentry.enabled", "true")
                .withProperty("sentry.dsn", "http://k@localhost:34567/1").withProperty("sentry.environment", "local");

        assertThatCode(() -> run(env, DeployEnvironment.LOCAL, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("sentry-local: LOCAL enabled with an unparseable DSN — fails closed")
    void should_fail_when_localEnablesSentryWithUnparseableDsn() {
        MockEnvironment env = localEnv().withProperty("sentry.enabled", "true")
                .withProperty("sentry.dsn", "not a dsn").withProperty("sentry.environment", "local");

        assertThatThrownBy(() -> run(env, DeployEnvironment.LOCAL, SmsMode.TURBOSMS))
                .hasMessageContaining("rule sentry-local").message().doesNotContain("not a dsn");
    }

    @Test
    @DisplayName("sentry-environment: enabled with sentry.environment != beautica.environment — fails")
    void should_fail_when_sentryEnvironmentDiffers() {
        MockEnvironment env = prodEnv().withProperty("sentry.enabled", "true").withProperty("sentry.dsn", EU_DSN)
                .withProperty("sentry.environment", "staging");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule sentry-environment").hasMessageContaining("sentry.environment")
                .message().doesNotContain("0123456789abcdef");
    }

    @Test
    @DisplayName("sentry-environment: enabled with matching lower-case token — passes (prod and staging)")
    void should_pass_when_sentryEnvironmentMatches() {
        MockEnvironment prod = prodEnv().withProperty("sentry.enabled", "true").withProperty("sentry.dsn", EU_DSN)
                .withProperty("sentry.environment", "prod");
        MockEnvironment staging = stagingEnv().withProperty("sentry.enabled", "true")
                .withProperty("sentry.dsn", EU_DSN).withProperty("sentry.environment", "staging");

        assertThatCode(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
        assertThatCode(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("sentry-environment: LOCAL enabled with a stray SENTRY_ENVIRONMENT value — fails")
    void should_fail_when_localSentryEnvironmentOverridden() {
        MockEnvironment env = localEnv().withProperty("sentry.enabled", "true")
                .withProperty("sentry.dsn", "http://k@127.0.0.1:34567/1").withProperty("sentry.environment", "prod");

        assertThatThrownBy(() -> run(env, DeployEnvironment.LOCAL, SmsMode.TURBOSMS))
                .hasMessageContaining("rule sentry-environment");
    }

    @Test
    @DisplayName("sentry-region: prod and staging DSN on the US ingest — fails, DSN not in message")
    void should_fail_when_dsnIsNotEuRegion() {
        MockEnvironment prod = prodEnv().withProperty("sentry.enabled", "true").withProperty("sentry.dsn", US_DSN)
                .withProperty("sentry.environment", "prod");
        MockEnvironment staging = stagingEnv().withProperty("sentry.enabled", "true")
                .withProperty("sentry.dsn", US_DSN).withProperty("sentry.environment", "staging");

        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule sentry-region").hasMessageContaining("sentry.dsn")
                .message().doesNotContain("0123456789abcdef").doesNotContain("o42");
        assertThatThrownBy(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("rule sentry-region");
    }

    @Test
    @DisplayName("sentry-region: a look-alike host (de.sentry.io.evil.test) — fails")
    void should_fail_when_dsnHostOnlyContainsEuSuffix() {
        MockEnvironment env = prodEnv().withProperty("sentry.enabled", "true")
                .withProperty("sentry.dsn", "https://k@o1.ingest.de.sentry.io.evil.test/1")
                .withProperty("sentry.environment", "prod");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule sentry-region");
    }

    @Test
    @DisplayName("sentry-dsn-required: PROD with a blank DSN — fails naming the rule")
    void should_fail_when_prodDsnBlank() {
        MockEnvironment prod = prodEnv().withProperty("sentry.enabled", "true").withProperty("sentry.dsn", "")
                .withProperty("sentry.environment", "prod");

        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule sentry-dsn-required").hasMessageContaining("sentry.dsn");
    }

    @Test
    @DisplayName("blank SENTRY_DSN — staging still boots (Sentry off)")
    void should_pass_when_dsnBlankInStaging() {
        MockEnvironment staging = stagingEnv().withProperty("sentry.enabled", "true").withProperty("sentry.dsn", "")
                .withProperty("sentry.environment", "staging");

        assertThatCode(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    // ---- Phase 367 D5/D9: prod required-env rules ----------------------------------------------------------

    @Test
    @DisplayName("prod-turbosms-token-blank: PROD without TURBOSMS_TOKEN — fails naming the rule")
    void should_fail_when_prodTurbosmsTokenBlank() {
        MockEnvironment env = prodEnv().withProperty("TURBOSMS_TOKEN", " ");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule prod-turbosms-token-blank").hasMessageContaining("TURBOSMS_TOKEN");
    }

    @Test
    @DisplayName("prod-turbosms-token-blank: the token never appears; a token set via app.sms.turbosms.token passes")
    void should_acceptTokenViaProperty_when_prodTurbosms() {
        MockEnvironment viaProperty = prodEnv().withProperty("TURBOSMS_TOKEN", "")
                .withProperty("app.sms.turbosms.token", SECRET);

        assertThatCode(() -> run(viaProperty, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod-admin-email-unset: ADMIN_EMAIL absent (only the yml default would apply) — fails")
    void should_fail_when_prodAdminEmailUnset() {
        MockEnvironment unset = prodEnvWithoutAdminEmail().withProperty("app.admin-email", "admin@beautica.app");

        assertThatThrownBy(() -> run(unset, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule prod-admin-email-unset").hasMessageContaining("ADMIN_EMAIL");
    }

    @Test
    @DisplayName("prod-admin-email-unset: ADMIN_EMAIL not email-shaped — fails, value not echoed")
    void should_fail_when_prodAdminEmailMalformed() {
        MockEnvironment env = prodEnv().withProperty("ADMIN_EMAIL", "not-an-email-" + SECRET);

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule prod-admin-email-unset").message().doesNotContain(SECRET);
    }

    @Test
    @DisplayName("prod-brevo-unconfigured: on the (now forbidden) smtp transport, PENDING/blank creds still WARN once each, no values")
    void should_warnOnce_when_prodBrevoPendingOrBlank(CapturedOutput output) {
        for (MockEnvironment env : List.of(
                prodEnv().withProperty("spring.mail.username", "PENDING").withProperty("spring.mail.password", "PENDING"),
                prodEnv().withProperty("spring.mail.username", "pending"),
                prodEnv().withProperty("spring.mail.password", " "))) {
            env.setProperty("app.mail.transport", "smtp");
            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .hasMessageContaining("rule prod-mail-transport");
        }

        assertThat(brevoWarnLines(output)).hasSize(3);
        assertThat(output.getAll()).doesNotContain("brevo-login").doesNotContain("brevo-key");
    }

    @Test
    @DisplayName("prod-brevo-unconfigured: real credentials — no WARN")
    void should_notWarn_when_prodBrevoConfigured(CapturedOutput output) {
        run(prodEnv(), DeployEnvironment.PROD, SmsMode.TURBOSMS);

        assertThat(brevoWarnLines(output)).isEmpty();
    }

    @Test
    @DisplayName("staging ignores every new PROD rule (no DSN, no admin e-mail, no Brevo creds) — passes, no WARN")
    void should_ignoreProdRules_when_staging(CapturedOutput output) {
        MockEnvironment staging = stagingEnv().withProperty("sentry.dsn", "");

        assertThatCode(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
        assertThat(brevoWarnLines(output)).isEmpty();
    }

    /** WARN log lines only: the test-name logger line itself mentions the rule. */
    private static List<String> brevoWarnLines(CapturedOutput output) {
        return output.getAll().lines()
                .filter(l -> l.contains(" WARN ") && l.contains("rule prod-brevo-unconfigured")).toList();
    }

    // ---------------------------------------------------------------- Phase 374 (Brevo HTTPS API transport)

    /** Prod on the API transport with no SMTP credentials at all (the Railway prod shape after cutover). */
    private static MockEnvironment prodApiEnv(String apiKey) {
        MockEnvironment env = prodEnv().withProperty("app.mail.transport", "brevo-api");
        env.setProperty("spring.mail.username", "");
        env.setProperty("spring.mail.password", "");
        if (apiKey != null) {
            env.setProperty("app.mail.brevo-api.api-key", apiKey);
        } else {
            ((java.util.Map<?, ?>) env.getPropertySources().get(
                    org.springframework.mock.env.MockPropertySource.MOCK_PROPERTIES_PROPERTY_SOURCE_NAME).getSource())
                    .remove("app.mail.brevo-api.api-key");
        }
        return env;
    }

    @Test
    @DisplayName("Phase 374 D8 — prod + brevo-api + blank/missing/PENDING key — fails prod-brevo-api-key-missing, names the env var only")
    void should_fail_when_prodBrevoApiKeyBlankOrPending() {
        for (MockEnvironment env : List.of(prodApiEnv(null), prodApiEnv(" "), prodApiEnv("PENDING"), prodApiEnv("pending"))) {
            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("rule prod-brevo-api-key-missing")
                    .hasMessageContaining("BREVO_API_KEY");
        }
    }

    @Test
    @DisplayName("Phase 374 — prod + brevo-api + real key and NO SMTP credentials — passes, no prod-brevo-unconfigured WARN")
    void should_pass_when_prodBrevoApiKeySetWithoutSmtpCredentials(CapturedOutput output) {
        assertThatCode(() -> run(prodApiEnv("xkeysib-" + SECRET), DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .doesNotThrowAnyException();

        assertThat(brevoWarnLines(output)).isEmpty();
        assertThat(output.getAll()).doesNotContain(SECRET);
    }

    @Test
    @DisplayName("Phase 374 audit — prod-mail-transport: prod on smtp fails (SMTP cannot leave Railway); no key rule")
    void should_failProdBoot_when_mailTransportIsSmtp(CapturedOutput output) {
        MockEnvironment env = prodEnv().withProperty("app.mail.transport", "smtp")
                .withProperty("spring.mail.password", "PENDING");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule prod-mail-transport: app.mail.transport must be brevo-api in prod")
                .message().doesNotContain("prod-brevo-api-key-missing");
        assertThat(brevoWarnLines(output)).hasSize(1);
    }

    @Test
    @DisplayName("Phase 374 audit — prod-brevo-api-base-url: any origin other than exactly https://api.brevo.com fails, no value echoed")
    void should_failProdBoot_when_brevoApiBaseUrlNotBrevoHttps() {
        for (String url : List.of("http://api.brevo.com", "https://api.brevo.com.evil-zq.example",
                "https://api.brevo.com/", "http://127.0.0.1:8089")) {
            MockEnvironment env = prodEnv().withProperty("app.mail.brevo-api.base-url", url);

            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .hasMessageContaining("rule prod-brevo-api-base-url")
                    .message().doesNotContain("evil-zq").doesNotContain("127.0.0.1");
        }
    }

    @Test
    @DisplayName("Phase 374 audit — prod-brevo-api-base-url: a relaxed env-var spelling (APP_MAIL_BREVOAPI_BASEURL) "
            + "that getProperty would miss is still caught, because the guard reads what the bean binds")
    void should_failProdBoot_when_baseUrlOverriddenViaEnvVarSpelling() {
        MockEnvironment env = prodEnv();
        ((java.util.Map<?, ?>) env.getPropertySources().get(
                org.springframework.mock.env.MockPropertySource.MOCK_PROPERTIES_PROPERTY_SOURCE_NAME).getSource())
                .remove("app.mail.brevo-api.base-url");
        env.getPropertySources().addFirst(new org.springframework.core.env.SystemEnvironmentPropertySource(
                org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                java.util.Map.of("APP_MAIL_BREVOAPI_BASEURL", "https://brevo-zq374.example.net")));
        assertThat(env.getProperty("app.mail.brevo-api.base-url"))
                .as("precondition: plain getProperty does not see this spelling").isNull();
        assertThat(org.springframework.boot.context.properties.bind.Binder.get(env)
                .bind("app.mail.brevo-api.base-url", String.class).orElse(null))
                .as("precondition: the binder (what BrevoApiProperties gets) does").isEqualTo("https://brevo-zq374.example.net");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule prod-brevo-api-base-url")
                .message().doesNotContain("brevo-zq374");
    }

    @Test
    @DisplayName("Phase 374 audit — prod-brevo-api-base-url: an unset base-url resolves to the Brevo default and passes")
    void should_pass_when_prodBrevoApiBaseUrlUnset() {
        MockEnvironment clean = prodEnv();
        ((java.util.Map<?, ?>) clean.getPropertySources().get(
                org.springframework.mock.env.MockPropertySource.MOCK_PROPERTIES_PROPERTY_SOURCE_NAME).getSource())
                .remove("app.mail.brevo-api.base-url");
        assertThat(clean.getProperty("app.mail.brevo-api.base-url")).as("precondition: base-url unset").isNull();

        assertThatCode(() -> run(clean, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Phase 374 audit — prod-mail-logo-url: the logo must be served from https://beautica.app/ in prod")
    void should_failProdBoot_when_logoUrlHostNotBeautica() {
        for (String url : List.of("https://cdn.example.com/logo.png", "https://beautica.app.evil.example/logo.png",
                "http://beautica.app/email/logo.png", "")) {
            MockEnvironment env = prodEnv().withProperty("app.mail.logo-url", url);

            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .hasMessageContaining("rule prod-mail-logo-url");
        }
    }

    @Test
    @DisplayName("Phase 374 — staging + brevo-api transport — fails staging-mail-transport")
    void should_fail_when_stagingTransportIsBrevoApi() {
        MockEnvironment env = stagingEnv().withProperty("app.mail.transport", "brevo-api");

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("rule staging-mail-transport");
    }

    @Test
    @DisplayName("Phase 374 — staging with BREVO_API_KEY (env or property) — fails staging-brevo-key-blank, no value")
    void should_fail_when_stagingHasBrevoApiKey() {
        for (MockEnvironment env : List.of(stagingEnv().withProperty("BREVO_API_KEY", SECRET),
                stagingEnv().withProperty("app.mail.brevo-api.api-key", SECRET))) {
            assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                    .hasMessageContaining("rule staging-brevo-key-blank: BREVO_API_KEY must be blank in staging")
                    .message().doesNotContain(SECRET);
        }
    }

    @Test
    @DisplayName("Phase 374 — mailKind is brevo-api for the API transport (checked before the host), else unchanged")
    void should_reportBrevoApiMailKind_when_transportBrevoApi() {
        MockEnvironment api = new MockEnvironment().withProperty("spring.mail.host", "mailpit")
                .withProperty("app.mail.transport", "brevo-api");
        MockEnvironment smtp = new MockEnvironment().withProperty("spring.mail.host", "smtp-relay.brevo.com")
                .withProperty("app.mail.transport", "smtp");

        assertThat(EnvironmentFingerprintGuard.mailKind(api)).isEqualTo("brevo-api");
        assertThat(EnvironmentFingerprintGuard.mailKind(smtp)).isEqualTo("brevo");
    }

    @Test
    @DisplayName("Phase 374 — an unknown app.mail.transport value fails the guard instead of silently meaning smtp")
    void should_fail_when_transportValueUnknown() {
        MockEnvironment env = prodEnv().withProperty("app.mail.transport", "bogus");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(org.springframework.boot.context.properties.bind.BindException.class);
    }

    @Test
    @DisplayName("sentryState: on only with enabled + DSN; never returns the DSN")
    void should_reportSentryState_when_banner() {
        assertThat(EnvironmentFingerprintGuard.sentryState(new MockEnvironment()
                .withProperty("sentry.enabled", "true").withProperty("sentry.dsn", EU_DSN))).isEqualTo("on");
        assertThat(EnvironmentFingerprintGuard.sentryState(new MockEnvironment()
                .withProperty("sentry.enabled", "true").withProperty("sentry.dsn", " "))).isEqualTo("off");
        assertThat(EnvironmentFingerprintGuard.sentryState(new MockEnvironment()
                .withProperty("sentry.enabled", "false").withProperty("sentry.dsn", EU_DSN))).isEqualTo("off");
    }

    @Test
    @DisplayName("sentry-debug: SENTRY_DEBUG=true in prod or staging — fails naming the rule, never the DSN")
    void should_fail_when_sentryDebugOutsideLocal() {
        MockEnvironment prod = prodEnv().withProperty("sentry.enabled", "true").withProperty("sentry.dsn", EU_DSN)
                .withProperty("sentry.environment", "prod").withProperty("sentry.debug", "true");
        MockEnvironment staging = stagingEnv().withProperty("sentry.debug", "TRUE");

        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule sentry-debug").hasMessageContaining("sentry.debug")
                .message().doesNotContain("0123456789abcdef").doesNotContain("o42");
        assertThatThrownBy(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("rule sentry-debug");
    }

    @Test
    @DisplayName("sentry-send-default-pii: true (or garbage) in prod/staging — fails")
    void should_fail_when_sendDefaultPiiOutsideLocal() {
        MockEnvironment prod = prodEnv().withProperty("sentry.send-default-pii", "true");
        MockEnvironment staging = stagingEnv().withProperty("sentry.send-default-pii", "yes");

        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule sentry-send-default-pii").hasMessageContaining("sentry.send-default-pii");
        assertThatThrownBy(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("rule sentry-send-default-pii");
    }

    @Test
    @DisplayName("sentry.debug / send-default-pii explicitly false in prod — passes; true in LOCAL — not this rule's concern")
    void should_pass_when_debugAndPiiFalseOrLocal() {
        MockEnvironment prod = prodEnv().withProperty("sentry.debug", "false")
                .withProperty("sentry.send-default-pii", "false");
        MockEnvironment local = localEnv().withProperty("sentry.debug", "true")
                .withProperty("sentry.send-default-pii", "true");

        assertThatCode(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
        assertThatCode(() -> run(local, DeployEnvironment.LOCAL, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod-turbosms-token-placeholder: PENDING/changeme/todo/xxx (any case) or a short token — fails, value not echoed")
    void should_fail_when_prodTurbosmsTokenIsPlaceholderOrShort() {
        for (String bad : List.of("PENDING", "ChangeMe", "todo", "XXX", "x", "short-token")) {
            MockEnvironment env = prodEnv().withProperty("TURBOSMS_TOKEN", bad);

            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .hasMessageContaining("rule prod-turbosms-token-placeholder")
                    .message().doesNotContain("=" + bad);
        }
    }

    @Test
    @DisplayName("prod-admin-email: a reserved/example ADMIN_EMAIL, or an APP_ADMIN_EMAIL override to one, fails")
    void should_fail_when_prodAdminEmailIsPlaceholderOrOverriddenToOne() {
        MockEnvironment raw = prodEnv().withProperty("ADMIN_EMAIL", "admin@example.com");
        MockEnvironment overridden = prodEnv().withProperty("app.admin-email", "ops@mail.example.org");
        MockEnvironment overriddenMalformed = prodEnv().withProperty("app.admin-email", "not-an-email");

        assertThatThrownBy(() -> run(raw, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule prod-admin-email-placeholder");
        assertThatThrownBy(() -> run(overridden, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule prod-admin-email-effective");
        assertThatThrownBy(() -> run(overriddenMalformed, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule prod-admin-email-effective");
    }

    @Test
    @DisplayName("prod-admin-email: a real override different from ADMIN_EMAIL passes")
    void should_pass_when_prodAdminEmailOverriddenToRealAddress() {
        MockEnvironment env = prodEnv().withProperty("app.admin-email", "ops@beautica.ua");

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("spring.factories instantiation of the guard takes the DeferredLogFactory constructor (deferred-log path)")
    void should_useDeferredLogPath_when_instantiatedBySpringFactoriesLoader() {
        org.springframework.boot.logging.DeferredLogFactory factory = org.mockito.Mockito.mock(
                org.springframework.boot.logging.DeferredLogFactory.class);
        org.apache.commons.logging.Log deferred = org.mockito.Mockito.mock(org.apache.commons.logging.Log.class);
        org.mockito.Mockito.when(factory.getLog(EnvironmentFingerprintGuard.class)).thenReturn(deferred);
        org.springframework.core.io.support.SpringFactoriesLoader loader =
                org.springframework.core.io.support.SpringFactoriesLoader.forDefaultResourceLocation(
                        getClass().getClassLoader());

        List<org.springframework.boot.EnvironmentPostProcessor> processors = loader.load(
                org.springframework.boot.EnvironmentPostProcessor.class,
                org.springframework.core.io.support.SpringFactoriesLoader.ArgumentResolver.of(
                        org.springframework.boot.logging.DeferredLogFactory.class, factory));

        EnvironmentFingerprintGuard guard = processors.stream()
                .filter(EnvironmentFingerprintGuard.class::isInstance)
                .map(EnvironmentFingerprintGuard.class::cast).findFirst().orElseThrow();
        assertThat(org.springframework.test.util.ReflectionTestUtils.getField(guard, "log")).isSameAs(deferred);
        assertThat(EnvironmentFingerprintGuard.class.getConstructors()).hasSize(1);
        org.mockito.Mockito.verify(factory).getLog(EnvironmentFingerprintGuard.class);
    }

    // ── Phase 382 D7 — Turnstile rules ───────────────────────────────────────────────────────

    @Test
    @DisplayName("prod with Turnstile disabled fails naming prod-turnstile-disabled, not the secret")
    void should_fail_when_prodTurnstileDisabled() {
        MockEnvironment env = prodEnv().withProperty("app.turnstile.enabled", "false");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod-turnstile-disabled")
                .hasMessageNotContaining(TURNSTILE_REAL_SECRET);
    }

    @Test
    @DisplayName("prod with a blank Turnstile secret fails naming prod-turnstile-secret-blank")
    void should_fail_when_prodTurnstileSecretBlank() {
        MockEnvironment env = prodEnv().withProperty("app.turnstile.secret-key", "  ");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod-turnstile-secret-blank");
    }

    @Test
    @DisplayName("prod with any Cloudflare test secret (1x/2x/3x) fails naming prod-turnstile-secret-test-key, never the value")
    void should_fail_when_prodTurnstileSecretIsTestKey() {
        for (String testKey : new String[] {"1x0000000000000000000000000000000AA",
                "2x0000000000000000000000000000000AA", "3x0000000000000000000000000000000AA"}) {
            MockEnvironment env = prodEnv().withProperty("app.turnstile.secret-key", testKey);

            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("prod-turnstile-secret-test-key")
                    .hasMessageNotContaining(testKey);
        }
    }

    @Test
    @DisplayName("staging with a REAL Turnstile secret fails naming staging-turnstile-secret-not-test-key, never the value")
    void should_fail_when_stagingTurnstileSecretIsReal() {
        MockEnvironment env = stagingEnv().withProperty("app.turnstile.secret-key", TURNSTILE_REAL_SECRET);

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("staging-turnstile-secret-not-test-key")
                .hasMessageNotContaining(TURNSTILE_REAL_SECRET);
    }

    @Test
    @DisplayName("staging accepts each of the three Cloudflare test secrets")
    void should_pass_when_stagingTurnstileSecretIsAnyTestKey() {
        for (String testKey : new String[] {"1x0000000000000000000000000000000AA",
                "2x0000000000000000000000000000000AA", "3x0000000000000000000000000000000AA"}) {
            MockEnvironment env = stagingEnv().withProperty("app.turnstile.secret-key", testKey);

            assertThatCode(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("prod with a redirected or non-Cloudflare siteverify URL fails naming prod-turnstile-siteverify-url")
    void should_fail_when_prodSiteverifyUrlIsNotCloudflare() {
        for (String url : new String[] {"https://evil.example/turnstile/v0/siteverify",
                "http://challenges.cloudflare.com/turnstile/v0/siteverify",
                "https://challenges.cloudflare.com/turnstile/v0/siteverify/", "http://localhost:8089/siteverify", ""}) {
            MockEnvironment env = prodEnv().withProperty("app.turnstile.siteverify-url", url);

            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .as("url=%s", url)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("prod-turnstile-siteverify-url");
        }
    }

    @ParameterizedTest(name = "[{index}] {0}=''{1}''")
    @CsvSource(delimiter = '|', value = {
            "app.turnstile.expected-action|''", "app.turnstile.expected-action|'   '",
            "app.turnstile.expected-action|review_submit",
            "app.turnstile.review-expected-action|''", "app.turnstile.review-expected-action|otp_send"})
    @DisplayName("prod with a blank or swapped Turnstile action fails naming prod-turnstile-action")
    void should_fail_when_prodTurnstileActionBlankOrWrong(String property, String value) {
        MockEnvironment env = prodEnv().withProperty(property, value);

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod-turnstile-action");
    }

    @Test
    @DisplayName("prod,staging (STAGING) leaves both Turnstile actions empty — prod-turnstile-action does not apply")
    void should_pass_when_stagingTurnstileActionsEmpty() {
        MockEnvironment env = stagingEnv().withProperty("app.turnstile.expected-action", "")
                .withProperty("app.turnstile.review-expected-action", "");

        assertThatCode(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod with the exact Cloudflare siteverify URL passes the URL rule")
    void should_pass_when_prodSiteverifyUrlIsCloudflare() {
        assertThatCode(() -> run(prodEnv(), DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    // ── Phase 404 audit: Telegram ──────────────────────────────────────────

    @Test
    @DisplayName("prod with Telegram enabled in capture mode — fails prod-telegram-mode")
    void should_failBoot_when_prodTelegramCapture() {
        MockEnvironment env = prodEnv().withProperty("app.telegram.enabled", "true")
                .withProperty("app.telegram.mode", "capture");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod-telegram-mode");
    }

    @Test
    @DisplayName("prod with Telegram enabled and mode unset (live) or explicitly live — passes")
    void should_pass_when_prodTelegramLive() {
        MockEnvironment unset = prodEnv().withProperty("app.telegram.enabled", "true");
        MockEnvironment live = prodEnv().withProperty("app.telegram.enabled", "true")
                .withProperty("app.telegram.mode", "live");

        assertThatCode(() -> run(unset, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
        assertThatCode(() -> run(live, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod with Telegram off in capture mode — passes (mode is only checked when enabled)")
    void should_pass_when_prodTelegramCaptureButDisabled() {
        MockEnvironment env = prodEnv().withProperty("app.telegram.mode", "capture");

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod with a non-Telegram api-base-url — fails prod-telegram-api-base-url, even with the flag off")
    void should_failBoot_when_prodTelegramApiBaseUrlNotTelegram() {
        for (String url : new String[]{"https://telegram.evil.example", "https://api.telegram.org/", "http://api.telegram.org"}) {
            MockEnvironment env = prodEnv().withProperty("app.telegram.api-base-url", url);

            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .hasMessageContaining("prod-telegram-api-base-url");
        }
    }

    @Test
    @DisplayName("prod with the exact Bot API origin — passes")
    void should_pass_when_prodTelegramApiBaseUrlExact() {
        MockEnvironment env = prodEnv().withProperty("app.telegram.api-base-url", "https://api.telegram.org");

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod with Telegram enabled and an unknown mode value — fails prod-telegram-mode (unconvertible is not live)")
    void should_failBoot_when_prodTelegramModeUnconvertible() {
        MockEnvironment env = prodEnv().withProperty("app.telegram.enabled", "true")
                .withProperty("app.telegram.mode", "shadow");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod-telegram-mode");
    }

    @Test
    @DisplayName("prod-telegram-api-base-url names the rule but never echoes the configured host")
    void should_notEchoHost_when_prodTelegramApiBaseUrlRejected() {
        MockEnvironment env = prodEnv().withProperty("app.telegram.api-base-url", "https://tg-zq77.evil.example");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("prod-telegram-api-base-url")
                .message().doesNotContain("tg-zq77");
    }

    @Test
    @DisplayName("prod with TELEGRAM_BOT_TOKEN set — passes (the staging-only token rule does not fire in prod)")
    void should_pass_when_prodHasTelegramToken() {
        MockEnvironment env = prodEnv().withProperty("TELEGRAM_BOT_TOKEN", "123456789:" + "x".repeat(35));

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    // ── Phase 432: staging runs its own bot; the prod bot is refused by identity ──

    /** Fake staging-bot fixtures, built (not literal) so gitleaks generic-api-key does not fire. */
    private static final String STAGING_BOT_TOKEN = "7000000001:" + "s".repeat(35);
    private static final String PROD_ID_TOKEN = EnvironmentFingerprintGuard.PROD_TELEGRAM_BOT_ID + ":" + "p".repeat(35);

    @Test
    @DisplayName("staging with a prod-id token (env var or bound property) — fails staging-telegram-not-prod-bot, no token or id echoed")
    void should_failNotProdBot_when_stagingHasProdIdToken() {
        MockEnvironment raw = stagingEnv().withProperty("TELEGRAM_BOT_TOKEN", PROD_ID_TOKEN);
        MockEnvironment bound = stagingEnv().withProperty("app.telegram.bot-token", " " + PROD_ID_TOKEN + " ");

        for (MockEnvironment env : new MockEnvironment[]{raw, bound}) {
            assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("staging-telegram-not-prod-bot")
                    .message().doesNotContain(PROD_ID_TOKEN).doesNotContain("p".repeat(35))
                    .doesNotContain(Long.toString(EnvironmentFingerprintGuard.PROD_TELEGRAM_BOT_ID));
        }
    }

    @Test
    @DisplayName("staging with the prod bot username in any case or with '@' — fails staging-telegram-not-prod-bot, username not echoed")
    void should_failNotProdBot_when_stagingHasProdUsername() {
        for (String username : new String[]{"beautica_app_bot", "@Beautica_App_Bot", "BEAUTICA_APP_BOT"}) {
            MockEnvironment raw = stagingEnv().withProperty("TELEGRAM_BOT_TOKEN", STAGING_BOT_TOKEN)
                    .withProperty("TELEGRAM_BOT_USERNAME", username);
            MockEnvironment bound = stagingEnv().withProperty("app.telegram.bot-username", username);

            for (MockEnvironment env : new MockEnvironment[]{raw, bound}) {
                assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                        .as("username=%s", username)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("staging-telegram-not-prod-bot")
                        .message().doesNotContainIgnoringCase("beautica_app_bot");
            }
        }
    }

    @Test
    @DisplayName("staging with the prod bot and the flag off — still fails (the rule runs whatever the flag)")
    void should_failNotProdBot_when_stagingProdBotFlagOff() {
        MockEnvironment env = stagingEnv().withProperty("app.telegram.enabled", "false")
                .withProperty("TELEGRAM_BOT_TOKEN", PROD_ID_TOKEN);

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .hasMessageContaining("staging-telegram-not-prod-bot");
    }

    @Test
    @DisplayName("staging with a non-prod token and username — passes with the flag on or off")
    void should_pass_when_stagingHasStagingBot() {
        for (String flag : new String[]{"true", "false"}) {
            MockEnvironment env = stagingEnv().withProperty("app.telegram.enabled", flag)
                    .withProperty("TELEGRAM_BOT_TOKEN", STAGING_BOT_TOKEN)
                    .withProperty("TELEGRAM_BOT_USERNAME", "bt_qa_x7k2_bot")
                    .withProperty("app.telegram.bot-token", STAGING_BOT_TOKEN)
                    .withProperty("app.telegram.bot-username", "bt_qa_x7k2_bot");

            assertThatCode(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                    .as("enabled=%s", flag).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("staging with a token whose id only contains the prod id — passes (the id is compared exactly)")
    void should_pass_when_stagingTokenIdMerelyContainsProdId() {
        MockEnvironment env = stagingEnv()
                .withProperty("TELEGRAM_BOT_TOKEN", "1" + EnvironmentFingerprintGuard.PROD_TELEGRAM_BOT_ID + ":" + "s".repeat(35));

        assertThatCode(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("staging with a malformed token (abc, 123, :x) — fails staging-telegram-token-format, token not echoed")
    void should_failTokenFormat_when_stagingTokenMalformed() {
        for (String token : new String[]{"abc", "123", ":x"}) {
            MockEnvironment env = stagingEnv().withProperty("TELEGRAM_BOT_TOKEN", token);

            assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                    .as("token=%s", token)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("staging-telegram-token-format")
                    .message().doesNotContain(token);
        }
    }

    @Test
    @DisplayName("staging with a blank or whitespace-only token — passes (as Railway renders an emptied var)")
    void should_pass_when_stagingTelegramTokenBlankOrWhitespace() {
        for (String token : new String[]{"", "   "}) {
            MockEnvironment env = stagingEnv().withProperty("TELEGRAM_BOT_TOKEN", token)
                    .withProperty("app.telegram.bot-token", token);

            assertThatCode(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("prod with the prod bot (token id and username) — passes (the staging-only rules do not fire in prod)")
    void should_pass_when_prodHasProdBot() {
        MockEnvironment env = prodEnv().withProperty("TELEGRAM_BOT_TOKEN", PROD_ID_TOKEN)
                .withProperty("TELEGRAM_BOT_USERNAME", "beautica_app_bot")
                .withProperty("app.telegram.bot-username", "beautica_app_bot");

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod with a malformed token — passes (staging-telegram-token-format is staging-only; TelegramProperties owns prod)")
    void should_pass_when_prodHasMalformedTokenFlagOff() {
        MockEnvironment env = prodEnv().withProperty("TELEGRAM_BOT_TOKEN", "abc");

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("PROD_TELEGRAM_BOT_ID / PROD_TELEGRAM_BOT_USERNAME are pinned to the owner-supplied values (432 D1)")
    void should_pinProdBotIdentity() {
        assertThat(EnvironmentFingerprintGuard.PROD_TELEGRAM_BOT_ID).isEqualTo(9132001358L);
        assertThat(EnvironmentFingerprintGuard.PROD_TELEGRAM_BOT_USERNAME).isEqualTo("beautica_app_bot");
    }

    // ── Phase 432 audit-fix cycle 2: prod-telegram-is-prod-bot ──

    private static MockEnvironment prodTelegramLive(String token, String username) {
        return prodEnv().withProperty("app.telegram.enabled", "true").withProperty("app.telegram.mode", "live")
                .withProperty("TELEGRAM_BOT_TOKEN", token).withProperty("app.telegram.bot-token", token)
                .withProperty("TELEGRAM_BOT_USERNAME", username).withProperty("app.telegram.bot-username", username);
    }

    @Test
    @DisplayName("prod, flag on + live, staging-bot or malformed token (env var or bound property) — fails prod-telegram-is-prod-bot, nothing echoed")
    void should_reject_when_prodUsesNonProdBot() {
        MockEnvironment both = prodTelegramLive(STAGING_BOT_TOKEN, "beautica_app_bot");
        MockEnvironment rawOnly = prodTelegramLive(PROD_ID_TOKEN, "beautica_app_bot")
                .withProperty("TELEGRAM_BOT_TOKEN", STAGING_BOT_TOKEN);
        MockEnvironment boundOnly = prodTelegramLive(PROD_ID_TOKEN, "beautica_app_bot")
                .withProperty("app.telegram.bot-token", STAGING_BOT_TOKEN);
        MockEnvironment malformed = prodTelegramLive("abc", "beautica_app_bot");

        for (MockEnvironment env : new MockEnvironment[]{both, rawOnly, boundOnly, malformed}) {
            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("prod-telegram-is-prod-bot")
                    .message().doesNotContain(STAGING_BOT_TOKEN).doesNotContain("7000000001")
                    .doesNotContain("s".repeat(35)).doesNotContain("beautica_app_bot");
        }
    }

    @Test
    @DisplayName("prod, flag on + live, prod-id token but another username (env var or bound property) — fails prod-telegram-is-prod-bot, username not echoed")
    void should_reject_when_prodUsernameMismatch() {
        MockEnvironment both = prodTelegramLive(PROD_ID_TOKEN, "bt_qa_x7k2_bot");
        MockEnvironment rawOnly = prodTelegramLive(PROD_ID_TOKEN, "beautica_app_bot")
                .withProperty("TELEGRAM_BOT_USERNAME", "bt_qa_x7k2_bot");
        MockEnvironment boundOnly = prodTelegramLive(PROD_ID_TOKEN, "beautica_app_bot")
                .withProperty("app.telegram.bot-username", "bt_qa_x7k2_bot");

        for (MockEnvironment env : new MockEnvironment[]{both, rawOnly, boundOnly}) {
            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .hasMessageContaining("prod-telegram-is-prod-bot")
                    .message().doesNotContain("bt_qa_x7k2_bot").doesNotContain(PROD_ID_TOKEN)
                    .doesNotContain(Long.toString(EnvironmentFingerprintGuard.PROD_TELEGRAM_BOT_ID));
        }
    }

    @Test
    @DisplayName("prod, flag on + live, prod bot (username in any case / with '@') — passes")
    void should_boot_when_prodBotAndFlagOn() {
        for (String username : new String[]{"beautica_app_bot", "@Beautica_App_Bot", "BEAUTICA_APP_BOT"}) {
            assertThatCode(() -> run(prodTelegramLive(PROD_ID_TOKEN, username), DeployEnvironment.PROD, SmsMode.TURBOSMS))
                    .as("username=%s", username).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("prod, flag off (or capture-free dark deploy) — passes with any token and username, including the staging bot's")
    void should_boot_when_prodFlagOffAnyToken() {
        for (String token : new String[]{STAGING_BOT_TOKEN, PROD_ID_TOKEN, "abc"}) {
            MockEnvironment env = prodTelegramLive(token, "bt_qa_x7k2_bot").withProperty("app.telegram.enabled", "false");

            assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).as("token=%s", token)
                    .doesNotThrowAnyException();
        }
    }

    // ── phase 439: SMSClub mode-dependent rules ────────────────────────────────

    private static final String SMSCLUB_TOKEN = "smsclub-fixture-token-value";

    @Test
    @DisplayName("phase 439: prod + smsclub + real SMSCLUB_TOKEN + blank TURBOSMS_TOKEN — passes (TurboSMS rules are mode-bound)")
    void should_pass_when_prodSmsClubHasTokenAndTurbosmsTokenIsBlank() {
        MockEnvironment env = prodEnv().withProperty("TURBOSMS_TOKEN", "").withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN);

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 439: prod-smsclub-token-blank — prod + smsclub without SMSCLUB_TOKEN fails, no TurboSMS rule named")
    void should_fail_when_prodSmsClubTokenBlank() {
        MockEnvironment env = prodEnv().withProperty("TURBOSMS_TOKEN", "").withProperty("SMSCLUB_TOKEN", " ");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB))
                .hasMessageContaining("rule prod-smsclub-token-blank").hasMessageContaining("SMSCLUB_TOKEN")
                .message().doesNotContain("prod-turbosms-token").doesNotContain("prod-sms-mode");
    }

    @Test
    @DisplayName("phase 439: prod-smsclub-token-blank — a token set via app.sms.smsclub.token passes")
    void should_acceptTokenViaProperty_when_prodSmsClub() {
        MockEnvironment env = prodEnv().withProperty("app.sms.smsclub.token", SMSCLUB_TOKEN);

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 439: prod-smsclub-token-placeholder — PENDING/changeme/short token fails, value not echoed")
    void should_fail_when_prodSmsClubTokenIsPlaceholderOrShort() {
        for (String bad : List.of("PENDING", "ChangeMe", "todo", "XXX", "short-token")) {
            MockEnvironment env = prodEnv().withProperty("SMSCLUB_TOKEN", bad);

            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB))
                    .as("token=%s", bad)
                    .hasMessageContaining("rule prod-smsclub-token-placeholder")
                    .message().doesNotContain("=" + bad).doesNotContain("prod-smsclub-token-blank");
        }
    }

    @Test
    @DisplayName("prod-smsclub-token-placeholder: a 15-char alphanumeric token (real SMSClub length) passes")
    void should_pass_when_prodSmsClubTokenIsFifteenChars() {
        MockEnvironment env = prodEnv().withProperty("SMSCLUB_TOKEN", "abcdefghijklmno");

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod-smsclub-token-placeholder: a token of exactly 12 chars (the SMSClub floor) passes — floor is inclusive")
    void should_pass_when_prodSmsClubTokenIsExactlyTwelveChars() {
        String token = "abcdefghijkl";
        MockEnvironment env = prodEnv().withProperty("SMSCLUB_TOKEN", token);

        assertThat(token).as("fixture must sit exactly on the floor").hasSize(12);
        assertThat(EnvironmentFingerprintGuard.MIN_SMSCLUB_TOKEN_LENGTH).as("SMSClub floor").isEqualTo(12);
        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod-smsclub-token-placeholder: an 11-char token (below the SMSClub floor) fails, minimum printed")
    void should_fail_when_prodSmsClubTokenIsElevenChars() {
        MockEnvironment env = prodEnv().withProperty("SMSCLUB_TOKEN", "abcdefghijk");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB))
                .hasMessageContaining("rule prod-smsclub-token-placeholder")
                .hasMessageContaining("at least " + EnvironmentFingerprintGuard.MIN_SMSCLUB_TOKEN_LENGTH + " characters")
                .message().doesNotContain("abcdefghijk");
    }

    @ParameterizedTest(name = "SMSCLUB_TOKEN=''{0}'' fails, value not echoed")
    @ValueSource(strings = {"changeme", "pending"})
    @DisplayName("prod-smsclub-token-placeholder: changeme / pending placeholders still fail under the 12-char floor")
    void should_fail_when_prodSmsClubTokenIsChangemeOrPending(String bad) {
        MockEnvironment env = prodEnv().withProperty("SMSCLUB_TOKEN", bad);

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB))
                .hasMessageContaining("rule prod-smsclub-token-placeholder")
                .message().doesNotContain(bad);
    }

    @Test
    @DisplayName("prod-smsclub-token-placeholder: a token padded to 13 chars but 11 after strip fails — floor applies post-strip")
    void should_fail_when_prodSmsClubTokenIsPaddedToTwelve() {
        String token = " abcdefghijk ";
        MockEnvironment env = prodEnv().withProperty("SMSCLUB_TOKEN", token);

        assertThat(token).as("raw fixture clears the floor").hasSize(13);
        assertThat(token.strip()).as("stripped fixture sits below the floor").hasSize(11);
        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB))
                .hasMessageContaining("rule prod-smsclub-token-placeholder")
                .message().doesNotContain("abcdefghijk");
    }

    @Test
    @DisplayName("prod-turbosms-token-placeholder: a 15-char token still fails (TurboSMS keeps the 16-char floor)")
    void should_fail_when_prodTurbosmsTokenIsFifteenChars() {
        MockEnvironment env = prodEnv().withProperty("TURBOSMS_TOKEN", "abcdefghijklmno");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule prod-turbosms-token-placeholder")
                .hasMessageContaining("at least " + EnvironmentFingerprintGuard.MIN_SMS_TOKEN_LENGTH + " characters")
                .message().doesNotContain("abcdefghijklmno");
    }

    @Test
    @DisplayName("phase 669 R4: staging smsclub + token + overridden URLs fails naming each staging rule, no value echoed")
    void should_failStaging_when_smsClubUrlsOverriddenWithToken() {
        MockEnvironment env = stagingEnv().withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN)
                .withProperty("app.sms.smsclub.base-url", "http://evil-zq.example/sms/send")
                .withProperty("app.sms.smsclub.balance-url", "http://evil-zq.example/sms/balance");

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.SMSCLUB))
                .hasMessageContaining("rule staging-smsclub-base-url")
                .hasMessageContaining("rule staging-smsclub-balance-url")
                .message().doesNotContain("evil-zq.example");
    }

    @Test
    @DisplayName("phase 669 R4: staging smsclub + token + default URLs passes")
    void should_passStaging_when_smsClubUrlsAreDefaults() {
        MockEnvironment env = stagingEnv().withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN)
                .withProperty("app.sms.smsclub.base-url", "https://im.smsclub.mobi/sms/send")
                .withProperty("app.sms.smsclub.balance-url", "https://im.smsclub.mobi/sms/balance");

        assertThatCode(() -> run(env, DeployEnvironment.STAGING, SmsMode.SMSCLUB)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 669 R4: staging capture + WireMock URLs stays unpinned and passes")
    void should_passStaging_when_captureModeUsesWireMockUrls() {
        MockEnvironment env = stagingEnv()
                .withProperty("app.sms.smsclub.base-url", "http://127.0.0.1:8089/sms/send")
                .withProperty("app.sms.smsclub.balance-url", "http://127.0.0.1:8089/sms/balance");

        assertThatCode(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 439: prod-smsclub-sender-blank — an explicitly blank sender name fails; unset uses the default")
    void should_fail_when_prodSmsClubSenderIsBlank() {
        MockEnvironment raw = prodEnv().withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN).withProperty("SMSCLUB_SENDER_NAME", "");
        MockEnvironment bound = prodEnv().withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN)
                .withProperty("app.sms.smsclub.sender-name", " ");
        MockEnvironment named = prodEnv().withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN)
                .withProperty("app.sms.smsclub.sender-name", "BEAUTY");

        assertThatThrownBy(() -> run(raw, DeployEnvironment.PROD, SmsMode.SMSCLUB))
                .hasMessageContaining("rule prod-smsclub-sender-blank");
        assertThatThrownBy(() -> run(bound, DeployEnvironment.PROD, SmsMode.SMSCLUB))
                .hasMessageContaining("rule prod-smsclub-sender-blank");
        assertThatCode(() -> run(named, DeployEnvironment.PROD, SmsMode.SMSCLUB)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 439 audit-fix: prod-smsclub-base-url — any endpoint other than exactly the SMSClub send URL "
            + "fails in prod smsclub mode, no value echoed")
    void should_failProdBoot_when_smsClubBaseUrlOverridden() {
        for (String url : List.of("http://im.smsclub.mobi/sms/send", "https://im.smsclub.mobi.evil-zq.example/sms/send",
                "https://im.smsclub.mobi/sms/send/", "http://127.0.0.1:8089/sms/send")) {
            MockEnvironment env = prodEnv().withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN)
                    .withProperty("app.sms.smsclub.base-url", url);

            assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB))
                    .hasMessageContaining("rule prod-smsclub-base-url")
                    .message().doesNotContain("evil-zq").doesNotContain("127.0.0.1").doesNotContain("http://im.");
        }
    }

    @Test
    @DisplayName("phase 439 audit-fix: prod-smsclub-base-url — the exact SMSClub send URL passes")
    void should_pass_when_prodSmsClubBaseUrlIsTheRealEndpoint() {
        MockEnvironment env = prodEnv().withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN)
                .withProperty("app.sms.smsclub.base-url", "https://im.smsclub.mobi/sms/send");

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 669: prod-smsclub-balance-url — any balance endpoint other than the SMSClub one fails, no value echoed")
    void should_failProdBoot_when_smsClubBalanceUrlOverridden() {
        MockEnvironment env = prodEnv().withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN)
                .withProperty("app.sms.smsclub.balance-url", "https://evil.example/sms/balance");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB))
                .hasMessageContaining("rule prod-smsclub-balance-url")
                .message().doesNotContain("evil.example");
    }

    @Test
    @DisplayName("phase 669: prod-smsclub-balance-url — the default balance URL passes in prod")
    void should_pass_when_prodSmsClubBalanceUrlIsTheRealEndpoint() {
        MockEnvironment env = prodEnv().withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN)
                .withProperty("app.sms.smsclub.balance-url", "https://im.smsclub.mobi/sms/balance");

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.SMSCLUB)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 669: a WireMock balance URL passes on staging")
    void should_pass_when_stagingUsesWireMockBalanceUrl() {
        MockEnvironment env = stagingEnv().withProperty("app.sms.smsclub.balance-url", "http://127.0.0.1:8089/sms/balance");

        assertThatCode(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 439: prod + turbosms — SMSClub rules never apply (blank SMSCLUB_TOKEN passes; TurboSMS rules unchanged)")
    void should_applyOnlyTurbosmsRules_when_prodModeIsTurbosms() {
        MockEnvironment blankSmsClub = prodEnv().withProperty("SMSCLUB_TOKEN", "").withProperty("SMSCLUB_SENDER_NAME", "");
        MockEnvironment blankTurbo = prodEnv().withProperty("TURBOSMS_TOKEN", "").withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN);

        assertThatCode(() -> run(blankSmsClub, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
        assertThatThrownBy(() -> run(blankTurbo, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .hasMessageContaining("rule prod-turbosms-token-blank")
                .message().doesNotContain("smsclub");
    }

    @Test
    @DisplayName("phase 439: staging-smsclub-token-present — capture + SMSCLUB_TOKEN (env or property) fails, value not echoed")
    void should_fail_when_stagingCaptureHasSmsClubToken() {
        MockEnvironment raw = stagingEnv().withProperty("SMSCLUB_TOKEN", SECRET);
        MockEnvironment bound = stagingEnv().withProperty("app.sms.smsclub.token", SECRET);

        for (MockEnvironment env : List.of(raw, bound)) {
            assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                    .hasMessageContaining("rule staging-smsclub-token-present").hasMessageContaining("SMSCLUB_TOKEN")
                    .message().doesNotContain(SECRET);
        }
    }

    @Test
    @DisplayName("phase 439: staging opt-in — smsclub mode is accepted, with or without SMSCLUB_TOKEN")
    void should_pass_when_stagingOptsIntoSmsClub() {
        MockEnvironment withToken = stagingEnv().withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN);

        assertThatCode(() -> run(withToken, DeployEnvironment.STAGING, SmsMode.SMSCLUB)).doesNotThrowAnyException();
        assertThatCode(() -> run(stagingEnv(), DeployEnvironment.STAGING, SmsMode.SMSCLUB)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("phase 439: staging opt-in does not lift staging-turbosms-token-blank")
    void should_keepTurbosmsTokenBan_when_stagingOptsIntoSmsClub() {
        MockEnvironment env = stagingEnv().withProperty("TURBOSMS_TOKEN", SECRET).withProperty("SMSCLUB_TOKEN", SMSCLUB_TOKEN);

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.SMSCLUB))
                .hasMessageContaining("rule staging-turbosms-token-blank")
                .message().doesNotContain("staging-sms-mode").doesNotContain("staging-smsclub-token-present");
    }

    // ── B514 (AUTH-54) — App Check rules ─────────────────────────────────────────────────────

    @Test
    @DisplayName("prod with App Check OFF fails naming prod-app-check-off")
    void should_fail_when_prodAppCheckOff() {
        MockEnvironment env = prodEnv().withProperty("app.auth.app-check.mode", "OFF");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod-app-check-off");
    }

    @Test
    @DisplayName("prod with App Check LOG_ONLY passes (the incident lever stays allowed)")
    void should_pass_when_prodAppCheckLogOnly() {
        MockEnvironment env = prodEnv().withProperty("app.auth.app-check.mode", "LOG_ONLY");

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod with App Check LOG_ONLY logs the prod-app-check-log-only alert at ERROR on boot")
    void should_logErrorAtBoot_when_prodAppCheckLogOnly() {
        MockEnvironment env = prodEnv().withProperty("app.auth.app-check.mode", "LOG_ONLY");
        env.setProperty("beautica.environment", DeployEnvironment.PROD.name());
        env.setProperty("beautica.sms.mode", SmsMode.TURBOSMS.name());
        org.apache.commons.logging.Log log = org.mockito.Mockito.mock(org.apache.commons.logging.Log.class);

        EnvironmentFingerprintGuard.verify(env, log);

        org.mockito.Mockito.verify(log).error(com.beautica.config.appcheck.AppCheckLogOnlyAlarm.LOG_ONLY_ALERT);
    }

    @Test
    @DisplayName("prod with App Check ENFORCE logs no App Check alert")
    void should_notLogAppCheckAlert_when_prodAppCheckEnforce() {
        MockEnvironment env = prodEnv().withProperty("app.auth.app-check.mode", "ENFORCE");
        env.setProperty("beautica.environment", DeployEnvironment.PROD.name());
        env.setProperty("beautica.sms.mode", SmsMode.TURBOSMS.name());
        org.apache.commons.logging.Log log = org.mockito.Mockito.mock(org.apache.commons.logging.Log.class);

        EnvironmentFingerprintGuard.verify(env, log);

        org.mockito.Mockito.verify(log, org.mockito.Mockito.never())
                .error(com.beautica.config.appcheck.AppCheckLogOnlyAlarm.LOG_ONLY_ALERT);
    }

    @Test
    @DisplayName("staging with App Check OFF passes (only prod refuses OFF)")
    void should_pass_when_stagingAppCheckOff() {
        MockEnvironment env = stagingEnv().withProperty("app.auth.app-check.mode", "OFF");

        assertThatCode(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod with a non-Google App Check JWKS URL fails naming prod-app-check-jwks-url")
    void should_fail_when_prodAppCheckJwksUrlRedirected() {
        MockEnvironment env = prodEnv().withProperty("app.auth.app-check.jwks-url", "https://evil.example/jwks");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod-app-check-jwks-url");
    }

    @Test
    @DisplayName("prod with a non-Google social JWKS URL fails naming prod-google-jwks-url")
    void should_fail_when_prodGoogleJwksUrlRedirected() {
        MockEnvironment env = prodEnv().withProperty("app.auth.social.google.jwks-url", "https://evil.example/certs");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod-google-jwks-url");
    }

    @Test
    @DisplayName("prod with the default Google certs URL passes the social JWKS rule")
    void should_notViolateGoogleJwksRule_when_prodUsesGoogleCerts() {
        MockEnvironment env = prodEnv().withProperty("app.auth.social.google.jwks-url",
                "https://www.googleapis.com/oauth2/v3/certs");

        try {
            run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS);
        } catch (IllegalStateException e) {
            assertThat(e.getMessage()).doesNotContain("prod-google-jwks-url");
        }
    }

    @Test
    @DisplayName("audit-fix: prod,local profile pair fails the local-profile rule")
    void should_fail_when_localProfileActiveWithProd() {
        MockEnvironment env = prodEnv();
        env.setActiveProfiles("prod", "local");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule local-profile: local profile must not be active with prod/staging or on Railway");
    }

    @Test
    @DisplayName("audit-fix: local profile on Railway fails the local-profile rule")
    void should_fail_when_localProfileActiveOnRailway() {
        MockEnvironment env = new MockEnvironment().withProperty("RAILWAY_ENVIRONMENT_NAME", "staging");
        env.setActiveProfiles("local");

        assertThatThrownBy(() -> run(env, DeployEnvironment.LOCAL, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule local-profile");
    }

    @Test
    @DisplayName("audit-fix: local profile alone (no Railway, no prod/staging) passes, even with relaxed auth limits")
    void should_pass_when_localProfileAlone() {
        MockEnvironment env = new MockEnvironment().withProperty("app.auth-limits.login-max-failures", "1000");
        env.setActiveProfiles("local");

        assertThatCode(() -> run(env, DeployEnvironment.LOCAL, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    static Stream<Arguments> authLimitCountDefaults() {
        AuthLimitsProperties d = AuthLimitsProperties.defaults();
        return Stream.of(
                Arguments.of("phone-otp-max-sends-per-window", (long) d.phoneOtpMaxSendsPerWindow()),
                Arguments.of("phone-otp-max-verify-attempts", (long) d.phoneOtpMaxVerifyAttempts()),
                Arguments.of("email-code-max-verify-attempts", (long) d.emailCodeMaxVerifyAttempts()),
                Arguments.of("login-max-failures", (long) d.loginMaxFailures()),
                Arguments.of("otp-verify-ip-capacity", d.otpVerifyIpCapacity()),
                Arguments.of("guest-booking-ip-capacity", d.guestBookingIpCapacity()),
                Arguments.of("social-signin-ip-capacity", d.socialSigninIpCapacity()),
                Arguments.of("phone-failed-verifies-per-day", (long) d.phoneFailedVerifiesPerDay()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("authLimitCountDefaults")
    @DisplayName("audit-fix: prod with any auth-limit count one above its default fails auth-limits-not-loosened")
    void should_fail_when_prodLoosensAuthLimitCount(String key, long defaultValue) {
        MockEnvironment env = prodEnv().withProperty("app.auth-limits." + key, String.valueOf(defaultValue + 1));

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule auth-limits-not-loosened")
                .hasMessageContaining("app.auth-limits." + key);
    }

    @Test
    @DisplayName("audit-fix: the auth-limits-not-loosened message names the property but never its configured value")
    void should_omitConfiguredValue_when_prodLoosensAuthLimit() {
        MockEnvironment env = prodEnv().withProperty("app.auth-limits.login-max-failures", "987654");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.auth-limits.login-max-failures")
                .hasMessageNotContaining("987654");
    }

    @Test
    @DisplayName("audit-fix: prod with an unbindable auth limit fails closed without echoing the value")
    void should_fail_when_prodAuthLimitUnbindable() {
        MockEnvironment env = prodEnv().withProperty("app.auth-limits.login-max-failures", "abc");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule auth-limits-not-loosened: app.auth-limits.* could not be bound")
                .hasMessageNotContaining("abc");
    }

    @Test
    @DisplayName("audit-fix: prod with login-lock-window below its default fails auth-limits-not-loosened")
    void should_fail_when_prodShortensLoginLockWindow() {
        MockEnvironment env = prodEnv().withProperty("app.auth-limits.login-lock-window", "1m");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.auth-limits.login-lock-window");
    }

    @Test
    @DisplayName("audit-fix: prod with every auth limit set to its default passes")
    void should_pass_when_prodAuthLimitsAreDefaults() {
        AuthLimitsProperties d = AuthLimitsProperties.defaults();
        MockEnvironment env = prodEnv()
                .withProperty("app.auth-limits.phone-otp-max-sends-per-window", String.valueOf(d.phoneOtpMaxSendsPerWindow()))
                .withProperty("app.auth-limits.phone-otp-max-verify-attempts", String.valueOf(d.phoneOtpMaxVerifyAttempts()))
                .withProperty("app.auth-limits.email-code-max-verify-attempts", String.valueOf(d.emailCodeMaxVerifyAttempts()))
                .withProperty("app.auth-limits.login-max-failures", String.valueOf(d.loginMaxFailures()))
                .withProperty("app.auth-limits.login-lock-window", d.loginLockWindow().toString())
                .withProperty("app.auth-limits.otp-verify-ip-capacity", String.valueOf(d.otpVerifyIpCapacity()))
                .withProperty("app.auth-limits.guest-booking-ip-capacity", String.valueOf(d.guestBookingIpCapacity()));

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("audit-fix: prod with tighter auth limits (lower count, longer lock window) passes")
    void should_pass_when_prodTightensAuthLimits() {
        MockEnvironment env = prodEnv()
                .withProperty("app.auth-limits.login-max-failures", "1")
                .withProperty("app.auth-limits.login-lock-window", "1h");

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("audit-fix: staging with a relaxed auth limit fails auth-limits-not-loosened too")
    void should_fail_when_stagingLoosensAuthLimits() {
        MockEnvironment env = stagingEnv().withProperty("app.auth-limits.otp-verify-ip-capacity", "100000");

        assertThatThrownBy(() -> run(env, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.auth-limits.otp-verify-ip-capacity");
    }

    @Test
    @DisplayName("prod shortens the OTP resend cooldown — boot fails (limits may only tighten)")
    void should_fail_when_prodShortensOtpResendCooldown() {
        MockEnvironment env = prodEnv().withProperty("app.auth-limits.otp-resend-cooldown-seconds", "59");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule auth-limits-not-loosened")
                .hasMessageContaining("app.auth-limits.otp-resend-cooldown-seconds");
    }

    @Test
    @DisplayName("prod lengthens the OTP resend cooldown — boot passes")
    void should_pass_when_prodLengthensOtpResendCooldown() {
        MockEnvironment env = prodEnv().withProperty("app.auth-limits.otp-resend-cooldown-seconds", "120")
                .withProperty("app.auth-limits.phone-failed-verifies-per-day", "5");

        assertThatCode(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }

    // ── B689 (D21) — Apple email adoption boot guard (rule apple-email-adoption) ──────────────────────

    private static List<String> appleRule(MockEnvironment env, int androidFloor, int iosFloor) {
        List<String> violations = new java.util.ArrayList<>();
        EnvironmentFingerprintGuard.checkAppleEmailAdoption(env, androidFloor, iosFloor,
                org.apache.commons.logging.LogFactory.getLog(EnvironmentFingerprintGuardTest.class), violations);
        return violations;
    }

    @ParameterizedTest(name = "{0} android={1} ios={2} violates={3}")
    @CsvSource({
            "true,  29, 30, true",
            "true,  30, 29, true",
            "true,  30, 30, false",
            "false, 0,  0,  false",
            "maybe, 30, 30, true"})
    @DisplayName("the Apple adoption flag needs both minimum builds at the floor")
    void should_requireBothFloors_when_appleAdoptionOn(String flag, int android, int ios, boolean violates) {
        MockEnvironment env = prodEnv().withProperty("app.auth.social.apple-email-adoption", flag)
                .withProperty("app.client-version.android.min-version-code", String.valueOf(android))
                .withProperty("app.client-version.ios.min-build-number", String.valueOf(ios));

        List<String> violations = appleRule(env, 30, 30);

        if (violates) {
            assertThat(violations).singleElement().asString().startsWith("rule apple-email-adoption");
        } else {
            assertThat(violations).isEmpty();
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"PROD", "STAGING"})
    @DisplayName("until the M690 builds exist, the Apple adoption flag refuses a staging/prod boot")
    void should_failBoot_when_appleAdoptionOnBeforeRelease(DeployEnvironment environment) {
        MockEnvironment env = rolloutEnv(environment)
                .withProperty("app.auth.social.apple-email-adoption", "true")
                .withProperty("app.client-version.android.min-version-code", "1000")
                .withProperty("app.client-version.ios.min-build-number", "1000");

        assertThatThrownBy(() -> run(env, environment, smsModeFor(environment)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule apple-email-adoption");
    }

    @Test
    @DisplayName("the local profile is not held to the Apple adoption floors")
    void should_boot_when_appleAdoptionOnLocally() {
        MockEnvironment env = new MockEnvironment().withProperty("app.auth.social.apple-email-adoption", "true");

        assertThatCode(() -> run(env, DeployEnvironment.LOCAL, SmsMode.CAPTURE)).doesNotThrowAnyException();
    }

    // ── AUTH-D29 — phone-first rollout boot guard (rule phone-first-rollout) ──────────────────────────

    private static MockEnvironment rolloutEnv(DeployEnvironment environment) {
        return environment == DeployEnvironment.PROD ? prodEnv() : stagingEnv();
    }

    private static SmsMode smsModeFor(DeployEnvironment environment) {
        return environment == DeployEnvironment.PROD ? SmsMode.TURBOSMS : SmsMode.CAPTURE;
    }

    @ParameterizedTest(name = "{0} {1}=true min={2}")
    @CsvSource({
            "PROD,    app.auth.require-phone-registration, 13",
            "PROD,    app.auth.require-verified-phone,     13",
            "STAGING, app.auth.require-phone-registration, 0",
            "STAGING, app.auth.require-verified-phone,     13"})
    @DisplayName("a REQUIRE_* flag on with min build below the phone-first floor — boot fails")
    void should_failBoot_when_requireFlagOnBelowPhoneFirstBuild(DeployEnvironment environment, String flag,
                                                               int minVersionCode) {
        MockEnvironment env = rolloutEnv(environment).withProperty(flag, "true")
                .withProperty("app.client-version.android.min-version-code", String.valueOf(minVersionCode));

        assertThatThrownBy(() -> run(env, environment, smsModeFor(environment)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule phone-first-rollout")
                .hasMessageContaining(String.valueOf(ClientBuildFloors.PHONE_FIRST_MIN_VERSION_CODE));
    }

    @ParameterizedTest(name = "{0} {1}=true")
    @CsvSource({
            "PROD,    app.auth.require-phone-registration",
            "PROD,    app.auth.require-verified-phone",
            "STAGING, app.auth.require-verified-phone"})
    @DisplayName("a REQUIRE_* flag on with min build at the phone-first floor — boot passes")
    void should_boot_when_requireFlagOnAtPhoneFirstBuild(DeployEnvironment environment, String flag) {
        MockEnvironment env = rolloutEnv(environment).withProperty(flag, "true")
                .withProperty("app.client-version.android.min-version-code",
                        String.valueOf(ClientBuildFloors.PHONE_FIRST_MIN_VERSION_CODE));

        assertThatCode(() -> run(env, environment, smsModeFor(environment))).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"PROD", "STAGING"})
    @DisplayName("App Check replay ENFORCE with min build below the limited-use floor — boot fails")
    void should_failBoot_when_replayEnforceBelowLimitedUseBuild(DeployEnvironment environment) {
        MockEnvironment env = rolloutEnv(environment).withProperty("app.auth.app-check.replay-mode", "ENFORCE")
                .withProperty("app.client-version.android.min-version-code",
                        String.valueOf(ClientBuildFloors.APP_CHECK_LIMITED_USE_MIN_VERSION_CODE - 1));

        assertThatThrownBy(() -> run(env, environment, smsModeFor(environment)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule phone-first-rollout")
                .hasMessageContaining("app.auth.app-check.replay-mode");
    }

    @ParameterizedTest(name = "{0} replay={1}")
    @CsvSource({"PROD, ENFORCE, 14", "PROD, LOG_ONLY, 0", "STAGING, OFF, 0", "STAGING, ENFORCE, 20"})
    @DisplayName("App Check replay mode allowed for the configured min build — boot passes")
    void should_boot_when_replayModeAllowedForMinimum(DeployEnvironment environment, String replayMode,
                                                      int minVersionCode) {
        MockEnvironment env = rolloutEnv(environment).withProperty("app.auth.app-check.replay-mode", replayMode)
                .withProperty("app.client-version.android.min-version-code", String.valueOf(minVersionCode));

        assertThatCode(() -> run(env, environment, smsModeFor(environment))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("rollout flags on in test or local — the rule does not apply, boot passes")
    void should_boot_when_flagsOnInTestOrLocal() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("app.auth.require-phone-registration", "true")
                .withProperty("app.auth.require-verified-phone", "true")
                .withProperty("app.auth.app-check.replay-mode", "ENFORCE");
        env.setActiveProfiles("test");

        assertThatCode(() -> EnvironmentFingerprintGuard.verify(env)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("an unbindable rollout flag — boot fails closed")
    void should_failBoot_when_rolloutFlagUnbindable() {
        MockEnvironment env = prodEnv().withProperty("app.auth.app-check.replay-mode", "SOMETIMES");

        assertThatThrownBy(() -> run(env, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule phone-first-rollout");
    }

    @Test
    @DisplayName("B687 (B-Q1): prod accepts exactly Apple's URLs and rejects a trailing slash, a look-alike host and http")
    void should_requireExactAppleUrls_when_prod() {
        Map<String, String> urls = Map.of(
                "jwks-url", SocialAuthProperties.APPLE_JWKS_URL,
                "token-url", SocialAuthProperties.APPLE_TOKEN_URL,
                "revoke-url", SocialAuthProperties.APPLE_REVOKE_URL);
        urls.forEach((key, exact) -> {
            String property = "app.auth.social.apple." + key;
            assertThatCode(() -> run(prodEnv().withProperty(property, exact), DeployEnvironment.PROD,
                    SmsMode.TURBOSMS)).doesNotThrowAnyException();
            for (String bad : List.of(exact + "/", exact.replace("appleid.apple.com", "appleid.apple.com.evil.example"),
                    exact.replace("https://", "http://"))) {
                assertThatThrownBy(() -> run(prodEnv().withProperty(property, bad), DeployEnvironment.PROD,
                        SmsMode.TURBOSMS)).hasMessageContaining("prod-apple-" + key);
            }
        });
    }

    // ── phase 525: client-ip-trust ──────────────────────────────────────────

    @ParameterizedTest(name = "trust-forwarded-headers=''{0}'' is refused in prod and staging")
    @CsvSource({"false", "FALSE", "off", "flase"})
    @DisplayName("phase 525: a deployed environment refuses a start that does not trust Railway's X-Real-IP")
    void should_fail_when_deployedEnvironmentDoesNotTrustClientIpHeader(String value) {
        MockEnvironment prod = prodEnv().withProperty("app.rate-limit.trust-forwarded-headers", value);
        MockEnvironment staging = stagingEnv().withProperty("app.rate-limit.trust-forwarded-headers", value);

        assertThatThrownBy(() -> run(prod, DeployEnvironment.PROD, SmsMode.TURBOSMS))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("rule client-ip-trust");
        assertThatThrownBy(() -> run(staging, DeployEnvironment.STAGING, SmsMode.CAPTURE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("rule client-ip-trust");
    }

    @Test
    @DisplayName("phase 525: the property absent or true is allowed deployed; false is allowed locally")
    void should_pass_when_clientIpTrustAbsentTrueOrLocal() {
        MockEnvironment local = new MockEnvironment()
                .withProperty("app.rate-limit.trust-forwarded-headers", "false");

        assertThatCode(() -> run(prodEnv(), DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
        assertThatCode(() -> run(prodEnv().withProperty("app.rate-limit.trust-forwarded-headers", "true"),
                DeployEnvironment.PROD, SmsMode.TURBOSMS)).doesNotThrowAnyException();
        assertThatCode(() -> run(local, DeployEnvironment.LOCAL, SmsMode.TURBOSMS)).doesNotThrowAnyException();
    }
}
