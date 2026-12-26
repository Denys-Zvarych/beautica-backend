package com.beautica.config;

import com.beautica.auth.turnstile.TurnstileProperties;
import com.beautica.config.appcheck.AppCheckProperties;
import com.beautica.booking.closure.ClosureReminderProperties;
import com.beautica.booking.crypto.GuestCancelTokenCipherProperties;
import com.beautica.booking.retention.GuestPiiRetentionProperties;
import com.beautica.common.observability.DbLatencyMonitorProperties;
import com.beautica.common.observability.ExternalCallSentryLimitProperties;
import com.beautica.moderation.config.ModerationActionLinkProperties;
import com.beautica.moderation.config.ModerationProperties;
import com.beautica.clientnote.crypto.ClientNoteCipherProperties;
import com.beautica.notification.crypto.OutboxCipherProperties;
import com.beautica.notification.service.OutboxBacklogMonitorProperties;
import com.beautica.review.config.ClientRatingProperties;
import com.beautica.review.invite.config.ReviewInviteProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({
        JwtConfig.class,
        OutboxCipherProperties.class,
        GuestCancelTokenCipherProperties.class,
        ClientNoteCipherProperties.class,
        PrivateR2Properties.class,
        OtpPepperConfig.class,
        PhoneHashPepperConfig.class,
        VerificationPolicyConfig.class,
        PasswordResetPolicyConfig.class,
        PasswordResetOtpPolicyConfig.class,
        RefreshTokenPolicyConfig.class,
        InternalApiKeyProperties.class,
        PublicBaseUrlProperties.class,
        SupportProperties.class,
        TurbosmsProperties.class,
        BookingSmsProperties.class,
        OutboxReclaimPolicyConfig.class,
        ClosureReminderProperties.class,
        InAppNotificationRetentionProperties.class,
        InAppNotificationCleanupProperties.class,
        DeploymentProperties.class,
        GuestPiiRetentionProperties.class,
        BookingLinksProperties.class,
        BookingInfoWorkerProperties.class,
        ClientIpProperties.class,
        TurnstileProperties.class,
        ModerationProperties.class,
        ModerationActionLinkProperties.class,
        ReviewInviteProperties.class,
        CloudflareCdnProperties.class,
        ClientVersionProperties.class,
        ExternalCallSentryLimitProperties.class,
        DbLatencyMonitorProperties.class,
        AuthConsentProperties.class,
        AppCheckProperties.class,
        InviteSmsPolicyConfig.class,
        AuthLimitsProperties.class,
        CatalogIconProperties.class,
        ClientRatingProperties.class,
        OutboxBacklogMonitorProperties.class,
        SocialAuthProperties.class
})
public class AppConfigProperties {
}
