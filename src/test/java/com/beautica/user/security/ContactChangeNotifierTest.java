package com.beautica.user.security;

import com.beautica.auth.Role;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.inapp.service.InAppNotificationService;
import com.beautica.notification.service.ContactChangeKind;
import com.beautica.notification.service.EmailNotificationService;
import com.beautica.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("ContactChangeNotifier — security notice after a phone / email change (B516, AUTH-D19)")
class ContactChangeNotifierTest {

    private static final Instant NOW = Instant.parse("2026-11-20T10:00:00Z");
    private static final UUID USER_ID = UUID.fromString("55555555-5555-5555-5555-555555555555");
    private static final String NEW_PHONE = "+380502222222";
    private static final String PASSWORD_HASH = new BCryptPasswordEncoder(4).encode("test-password");

    @Mock private InAppNotificationService inAppNotificationService;
    @Mock private EmailNotificationService emailNotificationService;
    @Mock private com.beautica.user.UserRepository userRepository;

    @Mock private com.beautica.notification.telegram.account.TelegramAccountSendRules telegramRules;

    private ContactChangeNotifier notifier;

    @BeforeEach
    void setUp() {
        notifier = new ContactChangeNotifier(inAppNotificationService, emailNotificationService, Runnable::run,
                Clock.fixed(NOW, ZoneOffset.UTC), userRepository,
                org.mockito.Mockito.mock(com.beautica.notification.service.NotificationOutboxService.class),
                telegramSettings(false), telegramRules);
    }

    private static com.beautica.config.TelegramAccountProperties telegramSettings(boolean live) {
        return new com.beautica.config.TelegramAccountProperties(java.util.Set.of(Role.CLIENT), live);
    }

    private static User phoneUser(String confirmedEmail) {
        User user = User.registerWithVerifiedPhone(NEW_PHONE, PASSWORD_HASH, Role.CLIENT, "Olena", null, null, NOW);
        ReflectionTestUtils.setField(user, "id", USER_ID);
        if (confirmedEmail != null) {
            user.confirmEmail(confirmedEmail);
        }
        return user;
    }

    @Test
    @DisplayName("a phone change writes the feed notice with the masked new number and emails it to the confirmed address")
    void should_notifyFeedAndConfirmedEmail_when_phoneChanged() {
        notifier.phoneChanged(phoneUser("olena@beautica.test"));

        verify(inAppNotificationService).notifySecurityNotice(
                InAppNotificationType.SECURITY_PHONE_CHANGED, USER_ID, "+380*****2222", NOW);
        verify(emailNotificationService).sendContactChangedEmail(
                "olena@beautica.test", ContactChangeKind.PHONE, "+380*****2222");
    }

    @Test
    @DisplayName("a phone change on an account without a confirmed email gets the feed notice only (NTF-D15)")
    void should_notifyFeedOnly_when_phoneChangedWithoutConfirmedEmail() {
        notifier.phoneChanged(phoneUser(null));

        verify(inAppNotificationService).notifySecurityNotice(
                InAppNotificationType.SECURITY_PHONE_CHANGED, USER_ID, "+380*****2222", NOW);
        verifyNoInteractions(emailNotificationService);
    }

    @Test
    @DisplayName("an email change stores the masked new email on the feed notice and mails it to the PREVIOUS confirmed address")
    void should_mailPreviousAddress_when_emailChanged() {
        notifier.emailChanged(USER_ID, "old@beautica.test", "new@beautica.test");

        verify(inAppNotificationService).notifySecurityNotice(
                InAppNotificationType.SECURITY_EMAIL_CHANGED, USER_ID, "n***@beautica.test", NOW);
        verify(emailNotificationService).sendContactChangedEmail(
                "old@beautica.test", ContactChangeKind.EMAIL, "n***@beautica.test");
    }

    @Test
    @DisplayName("a first email add has no previous address: feed notice only")
    void should_notifyFeedOnly_when_emailAdded() {
        notifier.emailChanged(USER_ID, null, "new@beautica.test");

        verify(inAppNotificationService).notifySecurityNotice(
                InAppNotificationType.SECURITY_EMAIL_CHANGED, USER_ID, "n***@beautica.test", NOW);
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any());
    }

    @Test
    @DisplayName("a saturated email executor never fails the committed change and the feed notice is still written")
    void should_notThrowAndStillWriteFeedNotice_when_emailExecutorRejects() {
        var saturated = new ContactChangeNotifier(inAppNotificationService, emailNotificationService, task -> {
            throw new TaskRejectedException("queue full");
        }, Clock.fixed(NOW, ZoneOffset.UTC), userRepository,
                org.mockito.Mockito.mock(com.beautica.notification.service.NotificationOutboxService.class),
                telegramSettings(false), telegramRules);

        assertThatCode(() -> saturated.emailChanged(USER_ID, "old@beautica.test", "new@beautica.test"))
                .doesNotThrowAnyException();
        verify(inAppNotificationService).notifySecurityNotice(
                InAppNotificationType.SECURITY_EMAIL_CHANGED, USER_ID, "n***@beautica.test", NOW);
        verifyNoInteractions(emailNotificationService);
    }

    @Test
    @DisplayName("the step-up lockout writes the feed notice with no value and mails the confirmed address")
    void should_notifyFeedAndConfirmedEmail_when_stepUpLockout() {
        org.mockito.Mockito.when(userRepository.findConfirmedEmailById(USER_ID))
                .thenReturn(java.util.Optional.of("olena@beautica.test"));

        notifier.stepUpLockout(USER_ID);

        verify(inAppNotificationService).notifySecurityNotice(
                InAppNotificationType.SECURITY_STEP_UP_LOCKOUT, USER_ID, null, NOW);
        verify(emailNotificationService).sendContactChangedEmail(
                "olena@beautica.test", ContactChangeKind.STEP_UP_LOCKOUT, null);
    }

    @Test
    @DisplayName("password reset with a confirmed email — feed notice plus contact-changed email")
    void should_notifyFeedAndConfirmedEmail_when_passwordReset() {
        notifier.passwordReset(phoneUser("olena@beautica.test"), java.util.List.of());

        verify(inAppNotificationService).notifySecurityNotice(
                InAppNotificationType.SECURITY_PASSWORD_RESET, USER_ID, null, NOW);
        verify(emailNotificationService).sendContactChangedEmail(
                "olena@beautica.test", ContactChangeKind.PASSWORD, null);
    }

    @Test
    @DisplayName("password reset without a confirmed email — feed notice only, no email")
    void should_notifyFeedOnly_when_passwordResetWithoutConfirmedEmail() {
        notifier.passwordReset(phoneUser(null), java.util.List.of());

        verify(inAppNotificationService).notifySecurityNotice(
                InAppNotificationType.SECURITY_PASSWORD_RESET, USER_ID, null, NOW);
        verifyNoInteractions(emailNotificationService);
    }

    @Test
    @DisplayName("password reset lists the kept sign-in providers (masked) in the email, which has no action link")
    void should_listLinkedProvidersInEmail_when_passwordResetKeepsIdentities() {
        var google = com.beautica.auth.social.UserIdentity.link(USER_ID, com.beautica.auth.social.SocialProvider.GOOGLE,
                "sub-1", "olena@gmail.com", true, false, NOW);

        notifier.passwordReset(phoneUser("olena@beautica.test"), java.util.List.of(google));

        verify(emailNotificationService).sendContactChangedEmail(
                "olena@beautica.test", ContactChangeKind.PASSWORD, "Google o***@gmail.com");
    }

    private ContactChangeNotifier liveNotifier() {
        return new ContactChangeNotifier(inAppNotificationService, emailNotificationService, Runnable::run,
                Clock.fixed(NOW, ZoneOffset.UTC), userRepository,
                org.mockito.Mockito.mock(com.beautica.notification.service.NotificationOutboxService.class),
                telegramSettings(true), telegramRules);
    }

    @Test
    @DisplayName("D29: a reset of an account with Telegram connected sends the mail with the Telegram line")
    void should_mailTelegramLine_when_resetWithLiveSettingsAndLink() {
        org.mockito.Mockito.when(telegramRules.linked(USER_ID)).thenReturn(true);

        liveNotifier().passwordReset(phoneUser("olena@beautica.test"), java.util.List.of());

        verify(emailNotificationService).sendPasswordChangedWithTelegramEmail("olena@beautica.test", null);
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any());
    }

    @Test
    @DisplayName("D29: no working link, today's mail")
    void should_mailTodaysNotice_when_resetWithoutLink() {
        liveNotifier().passwordReset(phoneUser("olena@beautica.test"), java.util.List.of());

        verify(emailNotificationService).sendContactChangedEmail(
                "olena@beautica.test", ContactChangeKind.PASSWORD, null);
        verify(emailNotificationService, never()).sendPasswordChangedWithTelegramEmail(any(), any());
    }

    @Test
    @DisplayName("D29: before the app settings are live the link is not even asked about")
    void should_mailTodaysNotice_when_appSettingsNotLive() {
        notifier.passwordReset(phoneUser("olena@beautica.test"), java.util.List.of());

        verify(emailNotificationService).sendContactChangedEmail(
                "olena@beautica.test", ContactChangeKind.PASSWORD, null);
        verifyNoInteractions(telegramRules);
    }
}
