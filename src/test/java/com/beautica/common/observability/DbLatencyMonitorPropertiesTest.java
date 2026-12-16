package com.beautica.common.observability;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DisplayName("DbLatencyMonitorProperties — binding, validation and the enabled switch (REL-30)")
class DbLatencyMonitorPropertiesTest {

    @Configuration
    @EnableConfigurationProperties(DbLatencyMonitorProperties.class)
    static class PropsConfig {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
            .withUserConfiguration(PropsConfig.class);

    private static String prop(String name, Object value) {
        return "app.db-latency-monitor." + name + "=" + value;
    }

    private static String rootMessage(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            all.append(c.getMessage()).append('\n');
        }
        return all.toString();
    }

    @Test
    @DisplayName("defaults bind to the documented thresholds when nothing is configured")
    void should_bindDocumentedDefaults_when_noPropertiesSet() {
        runner.run(ctx -> {
            DbLatencyMonitorProperties p = ctx.getBean(DbLatencyMonitorProperties.class);

            assertThat(p).extracting(DbLatencyMonitorProperties::enabled, DbLatencyMonitorProperties::intervalMs,
                            DbLatencyMonitorProperties::initialDelayMs, DbLatencyMonitorProperties::commitSlowMs,
                            DbLatencyMonitorProperties::window, DbLatencyMonitorProperties::trips,
                            DbLatencyMonitorProperties::checkpointSyncAlertMs,
                            DbLatencyMonitorProperties::recoveryProbes, DbLatencyMonitorProperties::sentryCronSlug,
                            DbLatencyMonitorProperties::volumeSizeMb, DbLatencyMonitorProperties::dbSizeAlertPercent)
                    .containsExactly(true, 60000L, 120000L, 1000L, 5, 3, 5000L, 10, "", 5120L, 70);
        });
    }

    @Test
    @DisplayName("kebab-case keys bind to the matching record components")
    void should_bindKebabCaseKeys_when_overridden() {
        runner.withPropertyValues(prop("commit-slow-ms", 250), prop("window", 8), prop("trips", 4),
                prop("checkpoint-sync-alert-ms", 7000), prop("recovery-probes", 3),
                prop("sentry-cron-slug", "db-write-probe")).run(ctx -> {
            DbLatencyMonitorProperties p = ctx.getBean(DbLatencyMonitorProperties.class);

            assertThat(p).extracting(DbLatencyMonitorProperties::commitSlowMs, DbLatencyMonitorProperties::window,
                            DbLatencyMonitorProperties::trips, DbLatencyMonitorProperties::checkpointSyncAlertMs,
                            DbLatencyMonitorProperties::recoveryProbes, DbLatencyMonitorProperties::sentryCronSlug)
                    .containsExactly(250L, 8, 4, 7000L, 3, "db-write-probe");
        });
    }

    @Test
    @DisplayName("boot fails when trips exceeds window")
    void should_failBoot_when_tripsExceedWindow() {
        runner.withPropertyValues(prop("window", 3), prop("trips", 4)).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(rootMessage(ctx.getStartupFailure())).contains("trips must not exceed window");
        });
    }

    @Test
    @DisplayName("boot succeeds when trips equals window (boundary)")
    void should_start_when_tripsEqualsWindow() {
        runner.withPropertyValues(prop("window", 4), prop("trips", 4)).run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    @DisplayName("commit-slow-ms = 0 is accepted (fire drill marks every sample slow)")
    void should_start_when_commitSlowMsZero() {
        runner.withPropertyValues(prop("commit-slow-ms", 0)).run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    @DisplayName("commit-slow-ms = -1 fails boot")
    void should_failBoot_when_commitSlowMsNegative() {
        runner.withPropertyValues(prop("commit-slow-ms", -1)).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("window = 0 fails boot")
    void should_failBoot_when_windowZero() {
        runner.withPropertyValues(prop("window", 0), prop("trips", 1)).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("trips = 0 fails boot")
    void should_failBoot_when_tripsZero() {
        runner.withPropertyValues(prop("trips", 0)).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("recovery-probes = 0 fails boot")
    void should_failBoot_when_recoveryProbesZero() {
        runner.withPropertyValues(prop("recovery-probes", 0)).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("checkpoint-sync-alert-ms = 0 fails boot")
    void should_failBoot_when_checkpointSyncAlertZero() {
        runner.withPropertyValues(prop("checkpoint-sync-alert-ms", 0)).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("initial-delay-ms = -1 fails boot")
    void should_failBoot_when_initialDelayNegative() {
        runner.withPropertyValues(prop("initial-delay-ms", -1)).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("interval-ms = 9999 fails boot (below the 10 s floor)")
    void should_failBoot_when_intervalBelowFloor() {
        runner.withPropertyValues(prop("interval-ms", 9999)).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("interval-ms = 10000 is accepted (boundary)")
    void should_start_when_intervalAtFloor() {
        runner.withPropertyValues(prop("interval-ms", 10000)).run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    @DisplayName("sentry-cron-slug 'DB-Probe!' fails boot")
    void should_failBoot_when_cronSlugInvalid() {
        runner.withPropertyValues(prop("sentry-cron-slug", "DB-Probe!")).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("sentry-cron-slug 'db-write-probe' passes")
    void should_start_when_cronSlugValid() {
        runner.withPropertyValues(prop("sentry-cron-slug", "db-write-probe"))
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    @DisplayName("volume-size-mb and db-size-alert-percent bind from kebab-case keys")
    void should_bindSizeKeys_when_overridden() {
        runner.withPropertyValues(prop("volume-size-mb", 10240), prop("db-size-alert-percent", 80)).run(ctx -> {
            DbLatencyMonitorProperties p = ctx.getBean(DbLatencyMonitorProperties.class);

            assertThat(p.volumeSizeMb()).isEqualTo(10240L);
            assertThat(p.dbSizeAlertPercent()).isEqualTo(80);
        });
    }

    @Test
    @DisplayName("volume-size-mb = 0 is accepted (size check off)")
    void should_start_when_volumeSizeZero() {
        runner.withPropertyValues(prop("volume-size-mb", 0)).run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    @DisplayName("volume-size-mb = -1 fails boot")
    void should_failBoot_when_volumeSizeNegative() {
        runner.withPropertyValues(prop("volume-size-mb", -1)).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("volume-size-mb = 16777216 binds (upper boundary)")
    void should_bind_when_volumeSizeAtUpperBound() {
        runner.withPropertyValues(prop("volume-size-mb", 16777216)).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(DbLatencyMonitorProperties.class).volumeSizeMb()).isEqualTo(16777216L);
        });
    }

    @Test
    @DisplayName("volume-size-mb = 16777217 fails boot (above the 16 TB cap)")
    void should_failBoot_when_volumeSizeAboveUpperBound() {
        runner.withPropertyValues(prop("volume-size-mb", 16777217)).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("db-size-alert-percent = 0 fails boot")
    void should_failBoot_when_alertPercentZero() {
        runner.withPropertyValues(prop("db-size-alert-percent", 0)).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("db-size-alert-percent = 101 fails boot")
    void should_failBoot_when_alertPercentAbove100() {
        runner.withPropertyValues(prop("db-size-alert-percent", 101)).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    @DisplayName("db-size-alert-percent = 1 and 100 are accepted (boundaries)")
    void should_start_when_alertPercentAtBounds() {
        runner.withPropertyValues(prop("db-size-alert-percent", 1)).run(ctx -> assertThat(ctx).hasNotFailed());
        runner.withPropertyValues(prop("db-size-alert-percent", 100)).run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    @DisplayName("DbLatencyMonitor bean exists when enabled=true (real @Autowired constructor boots)")
    void should_createMonitorBean_when_enabledTrue() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
                .withUserConfiguration(ConditionOnlyConfig.class, DbLatencyMonitor.class)
                .withPropertyValues(prop("enabled", true))
                .run(ctx -> assertThat(ctx).hasSingleBean(DbLatencyMonitor.class));
    }

    @Test
    @DisplayName("DbLatencyMonitor bean exists when enabled property is absent (matchIfMissing)")
    void should_createMonitorBean_when_enabledMissing() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
                .withUserConfiguration(ConditionOnlyConfig.class, DbLatencyMonitor.class)
                .run(ctx -> assertThat(ctx).hasSingleBean(DbLatencyMonitor.class));
    }

    @Test
    @DisplayName("no DbLatencyMonitor bean when enabled=false")
    void should_notCreateMonitorBean_when_disabled() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
                .withUserConfiguration(ConditionOnlyConfig.class, DbLatencyMonitor.class)
                .withPropertyValues(prop("enabled", false))
                .run(ctx -> assertThat(ctx).doesNotHaveBean(DbLatencyMonitor.class));
    }

    /** Registers the real annotated class so its @ConditionalOnProperty is evaluated. */
    @Configuration
    @EnableConfigurationProperties(DbLatencyMonitorProperties.class)
    static class ConditionOnlyConfig {
        @Bean
        DbLatencyProbe probe() {
            return mock(DbLatencyProbe.class);
        }

        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }
    }
}
