package com.beautica.config.appcheck;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("AppCheckProperties — boot validation (B514, AUTH-54)")
class AppCheckPropertiesTest {

    private static AppCheckProperties properties(AppCheckMode mode, String projectNumber, List<String> appIds) {
        AppCheckProperties properties = new AppCheckProperties();
        properties.setMode(mode);
        properties.setProjectNumber(projectNumber);
        properties.setAppIds(appIds);
        return properties;
    }

    @Test
    @DisplayName("should_boot_when_modeOffWithoutProjectNumber")
    void should_boot_when_modeOffWithoutProjectNumber() {
        AppCheckProperties properties = properties(AppCheckMode.OFF, null, List.of());

        assertThatCode(properties::afterPropertiesSet).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("should_failBoot_when_enforceWithoutProjectNumber")
    void should_failBoot_when_enforceWithoutProjectNumber() {
        AppCheckProperties properties = properties(AppCheckMode.ENFORCE, "", List.of("1:1:android:a"));

        assertThatThrownBy(properties::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APP_AUTH_APP_CHECK_PROJECT_NUMBER");
    }

    @Test
    @DisplayName("should_boot_when_logOnlyWithNonNumericProjectNumber (793 D22)")
    void should_boot_when_logOnlyWithNonNumericProjectNumber() {
        AppCheckProperties properties = properties(AppCheckMode.LOG_ONLY, "beautica-cb9fb", List.of("1:1:android:a"));

        assertThatCode(properties::afterPropertiesSet).doesNotThrowAnyException();
        assertThat(properties.hasUsableProjectNumber()).isFalse();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {" ", "beautica-cb9fb"})
    @DisplayName("793 D22: an unusable project number stops ENFORCE and not LOG_ONLY")
    void should_refuseOnlyEnforce_when_projectNumberUnusable(String projectNumber) {
        assertThatThrownBy(properties(AppCheckMode.ENFORCE, projectNumber,
                List.of("1:1:android:a"))::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APP_AUTH_APP_CHECK_PROJECT_NUMBER");
        assertThatCode(properties(AppCheckMode.LOG_ONLY, projectNumber,
                List.of("1:1:android:a"))::afterPropertiesSet).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("793 D22: an empty id list stops ENFORCE and not LOG_ONLY")
    void should_refuseOnlyEnforce_when_idListEmpty() {
        assertThatThrownBy(properties(AppCheckMode.ENFORCE, "123", List.of())::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APP_AUTH_APP_CHECK_APP_IDS");
        assertThatCode(properties(AppCheckMode.LOG_ONLY, "123", List.of())::afterPropertiesSet)
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @EnumSource(value = AppCheckMode.class, names = {"LOG_ONLY", "ENFORCE"})
    @DisplayName("793 D22: a blank jwks-url stops the start in both modes")
    void should_failBoot_when_jwksUrlBlank(AppCheckMode mode) {
        AppCheckProperties properties = properties(mode, "123", List.of("1:123:android:ab12"));
        properties.setJwksUrl(" ");

        assertThatThrownBy(properties::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.auth.app-check.jwks-url");
    }

    @Test
    @DisplayName("should_failBoot_when_enforceWithBlankAppIds")
    void should_failBoot_when_enforceWithBlankAppIds() {
        AppCheckProperties properties = properties(AppCheckMode.ENFORCE, "123", List.of(" "));

        assertThatThrownBy(properties::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APP_AUTH_APP_CHECK_APP_IDS");
    }

    @Test
    @DisplayName("should_deriveIssuerAudienceAndAppIds_when_configured")
    void should_deriveIssuerAudienceAndAppIds_when_configured() {
        AppCheckProperties properties = properties(AppCheckMode.ENFORCE, " 123 ",
                List.of(" 1:123:android:ab12 ", "", "1:123:ios:cd34"));

        properties.afterPropertiesSet();

        assertThat(properties.expectedIssuer()).isEqualTo("https://firebaseappcheck.googleapis.com/123");
        assertThat(properties.expectedAudience()).isEqualTo("projects/123");
        assertThat(properties.allowedAppIds()).containsExactly("1:123:android:ab12", "1:123:ios:cd34");
    }

    @ParameterizedTest(name = "''{0}''")
    @ValueSource(strings = {"1:999:android:ab12", "1:123:android", "1:123:ANDROID:ab12", "1:123:android:ab 12",
            "2:123:android:ab12", "1:123:web:ab12", "1:123:android:AB12"})
    @DisplayName("793 D13: a mistyped app id stops the start in ENFORCE")
    void should_failBoot_when_enforceWithMalformedAppId(String appId) {
        AppCheckProperties properties = properties(AppCheckMode.ENFORCE, "123", List.of("1:123:android:ab12", appId));

        assertThatThrownBy(properties::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APP_AUTH_APP_CHECK_APP_IDS");
    }

    @ParameterizedTest(name = "''{0}''")
    @ValueSource(strings = {"1:999:android:ab12", "1:123:android", "1:123:ANDROID:ab12", "1:123:android:ab 12",
            "1:123:android:AB12"})
    @DisplayName("793 D13: LOG_ONLY, the emergency lever, starts with a mistyped app id and names it")
    void should_boot_when_logOnlyWithMalformedAppId(String appId) {
        AppCheckProperties properties = properties(AppCheckMode.LOG_ONLY, "123", List.of(appId));

        assertThatCode(properties::afterPropertiesSet).doesNotThrowAnyException();
        assertThat(properties.malformedAppIds()).containsExactly(appId);
    }

    @Test
    @DisplayName("793 D13: a comma at the end and outer spaces are accepted")
    void should_boot_when_goodIdWithTrailingCommaAndSpaces() {
        AppCheckProperties properties = properties(AppCheckMode.ENFORCE, "123", List.of("  1:123:android:0af9  ", ""));

        assertThatCode(properties::afterPropertiesSet).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "{0} = {1}")
    @CsvSource({"threshold, 0", "threshold, -1", "threshold-no-build, 0", "threshold-no-build, -1",
            "window, 0", "window, -1", "cooldown, 0", "cooldown, -1"})
    @DisplayName("786: an alarm limit of zero or below stops the start, in every mode")
    void should_failBoot_when_alarmLimitNotPositive(String key, long value) {
        AppCheckProperties properties = properties(AppCheckMode.OFF, null, List.of());
        AppCheckProperties.Alarm alarm = properties.getAlarm();
        switch (key) {
            case "threshold" -> alarm.setThreshold((int) value);
            case "threshold-no-build" -> alarm.setThresholdNoBuild((int) value);
            case "window" -> alarm.setWindow(Duration.ofSeconds(value));
            default -> alarm.setCooldown(Duration.ofSeconds(value));
        }

        assertThatThrownBy(properties::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.auth.app-check.alarm." + key);
    }
}
