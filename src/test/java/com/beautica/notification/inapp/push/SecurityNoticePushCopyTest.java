package com.beautica.notification.inapp.push;

import com.beautica.notification.inapp.dto.NotificationParams;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PushCopy — B516 account security notice (AUTH-D19)")
class SecurityNoticePushCopyTest {

    @Test
    @DisplayName("a phone change push reads «Номер телефону змінено» + the support line, never the number (NTF-D01)")
    void should_renderPhoneNotice_when_phoneChanged() {
        var params = NotificationParams.securityNotice("+380*****4567");

        assertThat(PushCopy.title(InAppNotificationType.SECURITY_PHONE_CHANGED, true))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_TITLE_PHONE);
        assertThat(PushCopy.body(InAppNotificationType.SECURITY_PHONE_CHANGED, true, params))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_BODY)
                .doesNotContain("4567");
    }

    @Test
    @DisplayName("an email change push reads «Email для сповіщень змінено» + the support line, never the address (NTF-D01)")
    void should_renderEmailNotice_when_emailChanged() {
        var params = NotificationParams.securityNotice("o***@gmail.com");

        assertThat(PushCopy.title(InAppNotificationType.SECURITY_EMAIL_CHANGED, false))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_TITLE_EMAIL);
        assertThat(PushCopy.body(InAppNotificationType.SECURITY_EMAIL_CHANGED, false, params))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_BODY)
                .doesNotContain("gmail");
    }

    @Test
    @DisplayName("should_renderPasswordNotice_when_passwordReset")
    void should_renderPasswordNotice_when_passwordReset() {
        var params = NotificationParams.securityNotice(null);

        String title = PushCopy.title(InAppNotificationType.SECURITY_PASSWORD_RESET, true);
        String body = PushCopy.body(InAppNotificationType.SECURITY_PASSWORD_RESET, true, params);

        assertThat(title).isEqualTo(SecurityNoticeExpectedCopy.PUSH_TITLE_PASSWORD);
        assertThat(body).isEqualTo(SecurityNoticeExpectedCopy.PUSH_BODY_PASSWORD)
                .doesNotContainPattern("\\d{6}");
    }

    @Test
    @DisplayName("B673 (AUTH-118): the password-reset push carries no e-mail even when unlinkActions is populated")
    void should_renderNoEmail_when_passwordResetHasUnlinkActions() {
        var params = NotificationParams.passwordResetNotice(java.util.List.of(
                com.beautica.notification.inapp.dto.UnlinkAction.of(
                        com.beautica.auth.social.SocialProvider.GOOGLE, "o***@gmail.com")));

        String title = PushCopy.title(InAppNotificationType.SECURITY_PASSWORD_RESET, true);
        String body = PushCopy.body(InAppNotificationType.SECURITY_PASSWORD_RESET, true, params);

        assertThat(title).isEqualTo(SecurityNoticeExpectedCopy.PUSH_TITLE_PASSWORD)
                .doesNotContain("@").doesNotContain("o***");
        assertThat(body).isEqualTo(SecurityNoticeExpectedCopy.PUSH_BODY_PASSWORD)
                .doesNotContain("@").doesNotContain("o***").doesNotContain("gmail");
    }

    @Test
    @DisplayName("an identity-linked push reads «Додано спосіб входу» + the support line, never the provider email (D14, NTF-D01)")
    void should_renderIdentityLinkedNotice_when_providerLinked() {
        var params = NotificationParams.securityNotice("Google o***@gmail.com");

        assertThat(PushCopy.title(InAppNotificationType.SECURITY_IDENTITY_LINKED, true))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_TITLE_IDENTITY_LINKED);
        assertThat(PushCopy.body(InAppNotificationType.SECURITY_IDENTITY_LINKED, true, params))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_BODY)
                .doesNotContain("gmail");
    }

    @Test
    @DisplayName("an identity-unlinked push reads «Спосіб входу відключено» + the support line, never the provider email (D14, NTF-D01)")
    void should_renderIdentityUnlinkedNotice_when_providerUnlinked() {
        var params = NotificationParams.securityNotice("Google o***@gmail.com");

        assertThat(PushCopy.title(InAppNotificationType.SECURITY_IDENTITY_UNLINKED, false))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_TITLE_IDENTITY_UNLINKED);
        assertThat(PushCopy.body(InAppNotificationType.SECURITY_IDENTITY_UNLINKED, false, params))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_BODY)
                .doesNotContain("gmail");
    }

    @Test
    @DisplayName("a step-up lockout push reads its own title and «Усі сеанси завершено» body (B689)")
    void should_renderStepUpLockoutNotice_when_sessionsEnded() {
        var params = NotificationParams.securityNotice(null);

        assertThat(PushCopy.title(InAppNotificationType.SECURITY_STEP_UP_LOCKOUT, true))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_TITLE_STEP_UP_LOCKOUT);
        assertThat(PushCopy.body(InAppNotificationType.SECURITY_STEP_UP_LOCKOUT, true, params))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_BODY_STEP_UP_LOCKOUT);
    }

    @Test
    @DisplayName("a Telegram-connected push reads «Telegram підключено» + the support line (phase 772)")
    void should_renderTelegramLinkedNotice_when_chatLinked() {
        var params = NotificationParams.securityNotice(null);

        assertThat(PushCopy.title(InAppNotificationType.SECURITY_TELEGRAM_LINKED, true))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_TITLE_TELEGRAM_LINKED);
        assertThat(PushCopy.body(InAppNotificationType.SECURITY_TELEGRAM_LINKED, true, params))
                .isEqualTo(SecurityNoticeExpectedCopy.PUSH_BODY);
    }
}
