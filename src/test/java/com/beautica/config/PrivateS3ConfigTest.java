package com.beautica.config;

import com.beautica.media.service.PrivateBlobStorage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 622 (MED-66, D7) — {@link PrivateS3Config} boot guards: with R2 enabled a blank bucket / access key / secret /
 * account id, or a private bucket equal to the public one, fails boot naming the property and never a value; with R2
 * off it is the stub and needs no credentials.
 */
@DisplayName("PrivateS3Config — blank-credential and same-bucket boot checks (phase 622)")
class PrivateS3ConfigTest {

    private static final String SECRET = "private-secret-key-value-9xQ";

    @Configuration
    @EnableConfigurationProperties(PrivateR2Properties.class)
    static class PropertiesConfig {
    }

    private static ApplicationContextRunner runner(String... properties) {
        List<String> all = new ArrayList<>(List.of(
                "app.cloudflare-r2.enabled=true",
                "app.cloudflare-r2.account-id=acct",
                "app.cloudflare-r2.bucket=beautica-media-test",
                "app.cloudflare-r2-private.bucket=beautica-notes-test",
                "app.cloudflare-r2-private.access-key-id=AKIAPRIVATE",
                "app.cloudflare-r2-private.secret-access-key=" + SECRET));
        all.addAll(List.of(properties));
        return new ApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("prod"))
                .withUserConfiguration(PropertiesConfig.class, PrivateS3Config.class)
                .withPropertyValues(all.toArray(String[]::new));
    }

    /** Same configuration on a non-prod profile (local / test / staging = {@code prod,staging}). */
    private static ApplicationContextRunner runnerOn(String... profiles) {
        return runner("app.cloudflare-r2-private.access-key-id=", "app.cloudflare-r2-private.secret-access-key=")
                .withInitializer(context -> context.getEnvironment().setActiveProfiles(profiles));
    }

    @Test
    @DisplayName("D7: non-prod (local, test, staging) with blank private credentials boots the disabled stub")
    void should_bootDisabledStub_when_nonProdWithoutPrivateCredentials() {
        for (String[] profiles : new String[][]{{"local"}, {"test"}, {"prod", "staging"}, {}}) {
            runnerOn(profiles).run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(PrivateBlobStorage.class).isEnabled()).isFalse();
            });
        }
    }

    @Test
    @DisplayName("D7: non-prod with a blank private bucket also boots the disabled stub")
    void should_bootDisabledStub_when_nonProdWithBlankBucket() {
        runner("app.cloudflare-r2-private.bucket=")
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("local"))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(PrivateBlobStorage.class).isEnabled()).isFalse();
                });
    }

    @Test
    @DisplayName("off prod, only the private access key id set: boot fails naming the missing secret, no values")
    void should_failBoot_when_nonProdWithKeyIdOnly() {
        runner("app.cloudflare-r2-private.secret-access-key=")
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("local"))
                .run(context -> assertFailsNaming(context.getStartupFailure(),
                        "app.cloudflare-r2-private.secret-access-key"));
    }

    @Test
    @DisplayName("off prod, only the private secret set: boot fails naming the missing access key id")
    void should_failBoot_when_nonProdWithSecretOnly() {
        runner("app.cloudflare-r2-private.access-key-id=")
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("local"))
                .run(context -> assertFailsNaming(context.getStartupFailure(),
                        "app.cloudflare-r2-private.access-key-id"));
    }

    @Test
    @DisplayName("off prod, both private credentials blank: disabled stub, boot succeeds")
    void should_bootDisabledStub_when_nonProdWithBothCredentialsBlank() {
        runner("app.cloudflare-r2-private.access-key-id=", "app.cloudflare-r2-private.secret-access-key=")
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("local"))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(PrivateBlobStorage.class).isEnabled()).isFalse();
                });
    }

    @Test
    @DisplayName("D7: prod (without staging) with blank private credentials still fails boot naming the property")
    void should_failBoot_when_prodWithoutPrivateCredentials() {
        runner("app.cloudflare-r2-private.access-key-id=", "app.cloudflare-r2-private.secret-access-key=")
                .run(context -> assertFailsNaming(context.getStartupFailure(), "app.cloudflare-r2-private.access-key-id"));
    }

    @Test
    @DisplayName("R2 off (the default): the stub bean boots without any private credential and presigns a placeholder URL")
    void should_bootStub_when_r2Disabled() {
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesConfig.class, PrivateS3Config.class)
                .withPropertyValues("app.cloudflare-r2.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(PrivateBlobStorage.class);
                    PrivateBlobStorage storage = context.getBean(PrivateBlobStorage.class);
                    assertThat(storage.isEnabled()).isFalse();
                    assertThat(URI.create(storage.presignGet("client-notes/x/y.jpg", Duration.ofMinutes(15))).getHost())
                            .endsWith(".invalid");
                });
    }

    @Test
    @DisplayName("R2 on with a full private configuration: boots an enabled store that signs with the private endpoint")
    void should_bootEnabledStore_when_fullyConfigured() {
        runner().run(context -> {
            assertThat(context).hasNotFailed();
            PrivateBlobStorage storage = context.getBean(PrivateBlobStorage.class);
            assertThat(storage.isEnabled()).isTrue();
            URI url = URI.create(storage.presignGet("client-notes/n/k.jpg", PrivateBlobStorage.PRESIGN_TTL));
            assertThat(url.getHost()).isEqualTo("acct.r2.cloudflarestorage.com");
            assertThat(url.getPath()).startsWith("/beautica-notes-test/");
            assertThat(url.getQuery()).contains("X-Amz-Expires=900").contains("X-Amz-Signature=");
            assertThat(url.getQuery()).contains("X-Amz-Credential=AKIAPRIVATE/");
        });
    }

    @ParameterizedTest(name = "[{0}]")
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    @DisplayName("R2 on, blank private access key id: boot fails naming the property")
    void should_failBoot_when_accessKeyIdBlank(String blank) {
        runner("app.cloudflare-r2-private.access-key-id=" + (blank == null ? "" : blank))
                .run(context -> assertFailsNaming(context.getStartupFailure(), "app.cloudflare-r2-private.access-key-id"));
    }

    @ParameterizedTest(name = "[{0}]")
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    @DisplayName("R2 on, blank private secret access key: boot fails naming the property, never the other values")
    void should_failBoot_when_secretAccessKeyBlank(String blank) {
        runner("app.cloudflare-r2-private.secret-access-key=" + (blank == null ? "" : blank))
                .run(context -> assertFailsNaming(context.getStartupFailure(),
                        "app.cloudflare-r2-private.secret-access-key"));
    }

    @ParameterizedTest(name = "[{0}]")
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    @DisplayName("R2 on, blank private bucket: boot fails naming the property")
    void should_failBoot_when_privateBucketBlank(String blank) {
        runner("app.cloudflare-r2-private.bucket=" + (blank == null ? "" : blank))
                .run(context -> assertFailsNaming(context.getStartupFailure(), "app.cloudflare-r2-private.bucket"));
    }

    @Test
    @DisplayName("R2 on, blank account id: boot fails naming app.cloudflare-r2.account-id")
    void should_failBoot_when_accountIdBlank() {
        runner("app.cloudflare-r2.account-id=")
                .run(context -> assertFailsNaming(context.getStartupFailure(), "app.cloudflare-r2.account-id"));
    }

    @Test
    @DisplayName("R2 on, private bucket equal to the public bucket: boot fails (client-note photos never share it)")
    void should_failBoot_when_privateBucketEqualsPublicBucket() {
        runner("app.cloudflare-r2-private.bucket=beautica-media-test")
                .run(context -> {
                    assertFailsNaming(context.getStartupFailure(), "app.cloudflare-r2-private.bucket");
                    assertThat(rootMessage(context.getStartupFailure())).contains("must differ");
                });
    }

    @Test
    @DisplayName("R2 on, private credentials equal to the public bucket's credentials: boot fails (one token per bucket)")
    void should_failBoot_when_privateCredentialsEqualPublicCredentials() {
        runner("app.cloudflare-r2.access-key-id=AKIAPRIVATE", "app.cloudflare-r2.secret-access-key=" + SECRET)
                .run(context -> assertFailsNaming(context.getStartupFailure(), "app.cloudflare-r2-private"));
    }

    private static void assertFailsNaming(Throwable failure, String property) {
        assertThat(failure).as("the context must fail to start").isNotNull();
        assertThat(rootMessage(failure)).contains(property).doesNotContain(SECRET).doesNotContain("AKIAPRIVATE");
    }

    private static String rootMessage(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return root.getMessage();
    }
}
