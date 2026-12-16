package com.beautica.notification.sms;

import com.beautica.config.SmsClubProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SmsClubBalanceMonitor / Client — registered only for beautica.sms.mode=smsclub (phase 669)")
class SmsClubBalanceMonitorConditionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(RestClient.Builder.class, RestClient::builder)
            .withBean(SmsClubProperties.class, SmsClubProperties::new)
            .withUserConfiguration(SmsClubBalanceClient.class, SmsClubBalanceMonitor.class);

    @Test
    @DisplayName("mode smsclub registers both beans")
    void should_registerBothBeans_when_modeIsSmsClub() {
        runner.withPropertyValues("beautica.sms.mode=smsclub").run(ctx -> {
            assertThat(ctx).hasSingleBean(SmsClubBalanceClient.class);
            assertThat(ctx).hasSingleBean(SmsClubBalanceMonitor.class);
        });
    }

    @Test
    @DisplayName("mode turbosms registers neither")
    void should_registerNothing_when_modeIsTurbosms() {
        runner.withPropertyValues("beautica.sms.mode=turbosms").run(ctx -> {
            assertThat(ctx).doesNotHaveBean(SmsClubBalanceClient.class);
            assertThat(ctx).doesNotHaveBean(SmsClubBalanceMonitor.class);
        });
    }

    @Test
    @DisplayName("mode capture registers neither")
    void should_registerNothing_when_modeIsCapture() {
        runner.withPropertyValues("beautica.sms.mode=capture").run(ctx -> {
            assertThat(ctx).doesNotHaveBean(SmsClubBalanceClient.class);
            assertThat(ctx).doesNotHaveBean(SmsClubBalanceMonitor.class);
        });
    }
}
