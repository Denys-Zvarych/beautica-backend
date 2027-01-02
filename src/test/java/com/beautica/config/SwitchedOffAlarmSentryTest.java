package com.beautica.config;

import ch.qos.logback.classic.Logger;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.SentryEventCapture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The profile rule and the property names against the real {@code application.yml}, up to the Sentry event. */
@DisplayName("SwitchedOffAlarm — prod only, real property names, Sentry tags (phase 791 D1)")
class SwitchedOffAlarmSentryTest {

    private static final List<String> ALL_ON = List.of(
            "APP_AUTH_REQUIRE_PHONE_REGISTRATION=true", "APP_AUTH_REQUIRE_VERIFIED_PHONE=true",
            "FIREBASE_ENABLED=true", "APP_BOOKING_SMS_ENABLED=true", "APP_AUTH_GOOGLE_ENABLED=true");

    private final Logger logger = (Logger) LoggerFactory.getLogger(SwitchedOffAlarm.class);
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(SwitchedOffAlarm.class);

    @Test
    @DisplayName("prod with no variable at all: five events, each with both tags")
    void should_raiseFiveTaggedEvents_when_prodAndEveryVariableIsMissing() {
        runner.withPropertyValues("spring.profiles.active=prod").run(context -> {
            try (SentryEventCapture sentry = SentryEventCapture.attach(logger)) {
                context.getBean(SwitchedOffAlarm.class).check();

                assertThat(sentry.forwarded())
                        .extracting(e -> e.getTag(ExternalCallFailure.TAG_SERVICE) + "/"
                                + e.getTag(ExternalCallFailure.TAG_REASON))
                        .containsExactly("switch/phone_registration_off", "switch/verified_phone_off",
                                "fcm/disabled", "switch/booking_sms_off", "switch/google_sign_in_off");
            }
        });
    }

    @Test
    @DisplayName("prod with the five Railway variables on: no event")
    void should_raiseNothing_when_prodAndEveryVariableIsOn() {
        runner.withPropertyValues("spring.profiles.active=prod")
                .withPropertyValues(ALL_ON.toArray(String[]::new))
                .run(context -> {
                    try (SentryEventCapture sentry = SentryEventCapture.attach(logger)) {
                        context.getBean(SwitchedOffAlarm.class).check();

                        assertThat(sentry.forwarded()).isEmpty();
                    }
                });
    }

    @ParameterizedTest
    @CsvSource({
            "APP_AUTH_REQUIRE_PHONE_REGISTRATION, switch/phone_registration_off",
            "APP_AUTH_REQUIRE_VERIFIED_PHONE,     switch/verified_phone_off",
            "FIREBASE_ENABLED,                    fcm/disabled",
            "APP_BOOKING_SMS_ENABLED,             switch/booking_sms_off",
            "APP_AUTH_GOOGLE_ENABLED,             switch/google_sign_in_off"
    })
    @DisplayName("prod with one Railway variable missing: exactly that switch's event")
    void should_raiseThatSwitchOnly_when_oneVariableIsMissing(String variable, String event) {
        runner.withPropertyValues("spring.profiles.active=prod")
                .withPropertyValues(ALL_ON.stream().filter(v -> !v.startsWith(variable + "="))
                        .toArray(String[]::new))
                .run(context -> {
                    try (SentryEventCapture sentry = SentryEventCapture.attach(logger)) {
                        context.getBean(SwitchedOffAlarm.class).check();

                        assertThat(sentry.forwarded())
                                .extracting(e -> e.getTag(ExternalCallFailure.TAG_SERVICE) + "/"
                                        + e.getTag(ExternalCallFailure.TAG_REASON))
                                .containsExactly(event);
                    }
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod,staging", "local", "test"})
    @DisplayName("outside prod the alarm does not exist, whatever is off")
    void should_haveNoBean_when_notProd(String profiles) {
        runner.withPropertyValues("spring.profiles.active=" + profiles)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(SwitchedOffAlarm.class));
    }
}
