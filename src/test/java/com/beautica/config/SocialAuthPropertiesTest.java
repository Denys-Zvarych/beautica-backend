package com.beautica.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SocialAuthProperties — D6 boot validation and defaults (B671)")
class SocialAuthPropertiesTest {

    @Configuration
    @EnableConfigurationProperties(SocialAuthProperties.class)
    static class Config {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Config.class);

    private static final String CLIENT_ID_REQUIRED = "must be set when app.auth.social.google.enabled is true";
    private static final String ONE_CLIENT_ID = "exactly one client ID: no comma, no whitespace";
    private static final String GOOGLE_JWKS_HTTPS = "app.auth.social.google.jwks-url must be an https:// URL";
    private static final String APPLE_COMPLETE = "requires team-id, key-id, a parsable private-key and client-ids";

    /** B687 (B-Q2): the boot fails for THIS rule, not for any unrelated reason. */
    private static void assertBootFailsOn(org.springframework.boot.test.context.assertj.AssertableApplicationContext ctx,
                                          String rule) {
        assertThat(ctx).hasFailed();
        assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining(rule);
    }

    @Test
    @DisplayName("with nothing set both providers are off and the defaults bind")
    void should_bindDefaults_when_nothingSet() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            SocialAuthProperties p = ctx.getBean(SocialAuthProperties.class);
            assertThat(p.google().enabled()).isFalse();
            assertThat(p.google().clientId()).isEmpty();
            assertThat(p.google().jwksUrl()).isEqualTo(SocialAuthProperties.GOOGLE_JWKS_URL);
            assertThat(p.apple().enabled()).isFalse();
            assertThat(p.maxTokenAge()).isEqualTo(Duration.ofMinutes(10));
            assertThat(p.reauthMaxAge()).isEqualTo(Duration.ofMinutes(5));
            assertThat(p.ticketTtl()).isEqualTo(Duration.ofMinutes(15));
            assertThat(p.ticketMaxFailedAttempts()).isEqualTo(5);
        });
    }

    @Test
    @DisplayName("disabled with an empty client ID boots")
    void should_boot_when_disabledAndClientIdEmpty() {
        runner.withPropertyValues("app.auth.social.google.enabled=false", "app.auth.social.google.client-id=")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    @DisplayName("enabled with an empty client ID fails the boot")
    void should_failBoot_when_enabledAndClientIdEmpty() {
        runner.withPropertyValues("app.auth.social.google.enabled=true", "app.auth.social.google.client-id=")
                .run(ctx -> assertBootFailsOn(ctx, CLIENT_ID_REQUIRED));
    }

    @Test
    @DisplayName("two comma-separated client IDs fail the boot, enabled or not")
    void should_failBoot_when_clientIdListHasComma() {
        runner.withPropertyValues("app.auth.social.google.enabled=false", "app.auth.social.google.client-id=a.apps,b.apps")
                .run(ctx -> assertBootFailsOn(ctx, ONE_CLIENT_ID));
        runner.withPropertyValues("app.auth.social.google.enabled=true", "app.auth.social.google.client-id=a.apps,b.apps")
                .run(ctx -> assertBootFailsOn(ctx, ONE_CLIENT_ID));
    }

    @Test
    @DisplayName("a client ID with whitespace fails the boot")
    void should_failBoot_when_clientIdHasWhitespace() {
        runner.withPropertyValues("app.auth.social.google.enabled=true", "app.auth.social.google.client-id=a.apps b.apps")
                .run(ctx -> assertBootFailsOn(ctx, ONE_CLIENT_ID));
    }

    @Test
    @DisplayName("enabled with exactly one client ID boots")
    void should_boot_when_enabledWithOneClientId() {
        runner.withPropertyValues("app.auth.social.google.enabled=true",
                        "app.auth.social.google.client-id=123-web.apps.googleusercontent.com")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(SocialAuthProperties.class).google().enabled()).isTrue();
                });
    }

    @Test
    @DisplayName("non-positive durations and attempts fail the boot")
    void should_failBoot_when_limitsNonPositive() {
        runner.withPropertyValues("app.auth.social.ticket-ttl=0s").run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("app.auth.social.max-token-age=-1m").run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("app.auth.social.ticket-max-failed-attempts=0")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("a non-https, non-loopback JWKS URL fails the boot; https and a loopback stub boot")
    void should_validateJwksUrl() {
        runner.withPropertyValues("app.auth.social.google.jwks-url=http://evil.example/certs")
                .run(ctx -> assertBootFailsOn(ctx, GOOGLE_JWKS_HTTPS));
        runner.withPropertyValues("app.auth.social.google.jwks-url=javascript:alert(1)")
                .run(ctx -> assertBootFailsOn(ctx, GOOGLE_JWKS_HTTPS));
        runner.withPropertyValues("app.auth.social.google.jwks-url=https://jwks.test/certs")
                .run(ctx -> assertThat(ctx).hasNotFailed());
        runner.withPropertyValues("app.auth.social.google.jwks-url=http://localhost:8089/certs")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "jwks-url {0} is rejected")
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "http://localhost:1@attacker.example/certs",
            "http://localhost.attacker.example/",
            "https://user@jwks.test/certs",
            "ftp://jwks.test/certs",
            "http://[::bad",
            "https:///certs",
            "https://"})
    void should_rejectJwksUrl(String url) {
        runner.withPropertyValues("app.auth.social.google.jwks-url=" + url).run(ctx -> assertBootFailsOn(ctx, GOOGLE_JWKS_HTTPS));
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "jwks-url {0} is accepted")
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "http://localhost:8089/x", "http://127.0.0.1:8089/x", "https://jwks.test/certs"})
    void should_acceptJwksUrl(String url) {
        runner.withPropertyValues("app.auth.social.google.jwks-url=" + url).run(ctx -> assertThat(ctx).hasNotFailed());
    }

    // ---- B674 (D9, D10): the Apple block -------------------------------------------------------------------------

    private static String p8Pem() {
        try {
            java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("EC");
            generator.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            return "-----BEGIN PRIVATE KEY-----\n" + java.util.Base64.getMimeEncoder(64, "\n".getBytes())
                    .encodeToString(generator.generateKeyPair().getPrivate().getEncoded())
                    + "\n-----END PRIVATE KEY-----";
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private org.springframework.boot.test.context.runner.ApplicationContextRunner appleRunner(boolean enabled,
            String teamId, String keyId, String privateKey, String clientIds) {
        return runner.withPropertyValues("app.auth.social.apple.enabled=" + enabled,
                "app.auth.social.apple.team-id=" + teamId, "app.auth.social.apple.key-id=" + keyId,
                "app.auth.social.apple.private-key=" + privateKey.replace("\n", "\\n"),
                "app.auth.social.apple.client-ids=" + clientIds);
    }

    @Test
    @DisplayName("Apple defaults: off, unconfigured, Apple's own URLs, token-key-version 1")
    void should_bindAppleDefaults_when_nothingSet() {
        runner.run(ctx -> {
            SocialAuthProperties.Apple apple = ctx.getBean(SocialAuthProperties.class).apple();
            assertThat(apple.enabled()).isFalse();
            assertThat(apple.configured()).isFalse();
            assertThat(apple.clientIds()).isEmpty();
            assertThat(apple.jwksUrl()).isEqualTo(SocialAuthProperties.APPLE_JWKS_URL);
            assertThat(ctx.getBean(SocialAuthProperties.class).tokenKeyVersion()).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("enabled with every key set boots; the first bundle ID is the primary one")
    void should_boot_when_appleEnabledAndComplete() {
        appleRunner(true, "TEAM123456", "KEYID12345", p8Pem(), "com.beautica.app,com.beautica.app.staging").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            SocialAuthProperties.Apple apple = ctx.getBean(SocialAuthProperties.class).apple();
            assertThat(apple.clientIds()).containsExactly("com.beautica.app", "com.beautica.app.staging");
            assertThat(apple.primaryClientId()).isEqualTo("com.beautica.app");
            assertThat(apple.configured()).isTrue();
        });
    }

    @Test
    @DisplayName("configured (team-id) with the full set but switched off boots")
    void should_boot_when_appleConfiguredCompleteButOff() {
        appleRunner(false, "TEAM123456", "KEYID12345", p8Pem(), "com.beautica.app")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "team-id set, switched off, without {0} fails the boot")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"key-id", "private-key", "client-ids"})
    void should_failBoot_when_appleConfiguredOffAndPartial(String missing) {
        String pem = p8Pem();
        appleRunner(false, "TEAM123456", missing.equals("key-id") ? "" : "KEYID12345",
                missing.equals("private-key") ? "" : pem, missing.equals("client-ids") ? "" : "com.beautica.app")
                .run(ctx -> assertBootFailsOn(ctx, APPLE_COMPLETE));
    }

    @Test
    @DisplayName("team-id alone (nothing else) fails the boot")
    void should_failBoot_when_onlyTeamIdSet() {
        runner.withPropertyValues("app.auth.social.apple.team-id=TEAM123456")
                .run(ctx -> assertBootFailsOn(ctx, APPLE_COMPLETE));
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "enabled without {0} fails the boot")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"team-id", "key-id", "private-key", "client-ids"})
    void should_failBoot_when_appleEnabledAndKeyMissing(String missing) {
        String pem = p8Pem();
        appleRunner(true, missing.equals("team-id") ? "" : "TEAM123456", missing.equals("key-id") ? "" : "KEYID12345",
                missing.equals("private-key") ? "" : pem, missing.equals("client-ids") ? "" : "com.beautica.app")
                .run(ctx -> assertBootFailsOn(ctx, APPLE_COMPLETE));
    }

    @Test
    @DisplayName("an unparsable private key fails the boot, enabled or not")
    void should_failBoot_when_applePrivateKeyUnparsable() {
        appleRunner(true, "TEAM123456", "KEYID12345", "not-a-key", "com.beautica.app")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("app.auth.social.apple.private-key=not-a-key")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("an RSA key (not EC P-256) fails the boot")
    void should_failBoot_when_applePrivateKeyIsRsa() throws Exception {
        java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String rsa = "-----BEGIN PRIVATE KEY-----\n" + java.util.Base64.getEncoder()
                .encodeToString(generator.generateKeyPair().getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----";

        appleRunner(true, "TEAM123456", "KEYID12345", rsa, "com.beautica.app")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("token-key-version outside 1..255 fails the boot")
    void should_failBoot_when_tokenKeyVersionOutOfRange() {
        runner.withPropertyValues("app.auth.social.token-key-version=0").run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("app.auth.social.token-key-version=256").run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("toString never prints a key")
    void should_redactSecrets_inToString() {
        appleRunner(true, "TEAM123456", "KEYID12345", p8Pem(), "com.beautica.app")
                .withPropertyValues("app.auth.social.token-key=c2VjcmV0LWtleS12YWx1ZQ==").run(ctx -> {
                    String text = ctx.getBean(SocialAuthProperties.class).toString();
                    assertThat(text).doesNotContain("c2VjcmV0LWtleS12YWx1ZQ==").doesNotContain("BEGIN");
                });
    }
}
