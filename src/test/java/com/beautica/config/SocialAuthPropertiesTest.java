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
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("two comma-separated client IDs fail the boot, enabled or not")
    void should_failBoot_when_clientIdListHasComma() {
        runner.withPropertyValues("app.auth.social.google.enabled=false", "app.auth.social.google.client-id=a.apps,b.apps")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("app.auth.social.google.enabled=true", "app.auth.social.google.client-id=a.apps,b.apps")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("a client ID with whitespace fails the boot")
    void should_failBoot_when_clientIdHasWhitespace() {
        runner.withPropertyValues("app.auth.social.google.enabled=true", "app.auth.social.google.client-id=a.apps b.apps")
                .run(ctx -> assertThat(ctx).hasFailed());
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
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("app.auth.social.google.jwks-url=javascript:alert(1)")
                .run(ctx -> assertThat(ctx).hasFailed());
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
        runner.withPropertyValues("app.auth.social.google.jwks-url=" + url).run(ctx -> assertThat(ctx).hasFailed());
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "jwks-url {0} is accepted")
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "http://localhost:8089/x", "http://127.0.0.1:8089/x", "https://jwks.test/certs"})
    void should_acceptJwksUrl(String url) {
        runner.withPropertyValues("app.auth.social.google.jwks-url=" + url).run(ctx -> assertThat(ctx).hasNotFailed());
    }
}
