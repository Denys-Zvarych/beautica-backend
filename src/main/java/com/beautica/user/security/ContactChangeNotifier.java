package com.beautica.user.security;

import com.beautica.auth.social.SocialProvider;
import com.beautica.auth.social.UserIdentity;
import com.beautica.common.util.ContactMask;
import com.beautica.config.TelegramAccountProperties;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.inapp.service.InAppNotificationService;
import com.beautica.notification.service.ContactChangeKind;
import com.beautica.notification.service.EmailNotificationService;
import com.beautica.notification.service.NotificationOutboxService;
import com.beautica.notification.telegram.account.TelegramAccountSendRules;
import com.beautica.user.AfterCommitHandOff;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * B516 (AUTH-D19) — the security notice after a phone CHANGE or a notifications email ADD / CHANGE: detection for a
 * hijacked session (the current password is the control). REUSE-FIRST: the in-app feed row (+ push via its outbox
 * twin when push is on) is {@link InAppNotificationService#notifySecurityNotice}; the email is
 * {@link EmailNotificationService#sendContactChangedEmail} on {@code emailExecutor} after commit. Never an SMS
 * (NTF-D14), never a code; the new value is shown masked only, and the feed row stores that masked value as it was
 * at the time of the change.
 *
 * <p>Email goes only to a CONFIRMED address (NTF-D15): the confirmed email on a phone change, the PREVIOUS confirmed
 * email on an email change; an email ADD (no previous address) gets the feed + push only.
 */
@Component
public class ContactChangeNotifier {

    private static final Logger log = LoggerFactory.getLogger(ContactChangeNotifier.class);
    private static final String MASK_ONLY = "***";
    private static final ZoneId KYIV = ZoneId.of("Europe/Kyiv");
    private static final DateTimeFormatter KYIV_TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    private final InAppNotificationService inAppNotificationService;
    private final EmailNotificationService emailNotificationService;
    private final TaskExecutor emailExecutor;
    private final Clock clock;
    private final UserRepository userRepository;
    private final NotificationOutboxService notificationOutboxService;
    private final TelegramAccountProperties telegramProperties;
    private final TelegramAccountSendRules telegramRules;

    public ContactChangeNotifier(InAppNotificationService inAppNotificationService,
                                 EmailNotificationService emailNotificationService,
                                 @Qualifier("emailExecutor") TaskExecutor emailExecutor,
                                 Clock clock,
                                 UserRepository userRepository,
                                 NotificationOutboxService notificationOutboxService,
                                 TelegramAccountProperties telegramProperties,
                                 TelegramAccountSendRules telegramRules) {
        this.telegramProperties = telegramProperties;
        this.telegramRules = telegramRules;
        this.notificationOutboxService = notificationOutboxService;
        this.userRepository = userRepository;
        this.inAppNotificationService = inAppNotificationService;
        this.emailNotificationService = emailNotificationService;
        this.emailExecutor = emailExecutor;
        this.clock = clock;
    }

    /** Call after the new phone is written on {@code user}, inside the changing transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void phoneChanged(User user) {
        String maskedPhone = ContactMask.phone(user.getPhoneNumber());
        inAppNotificationService.notifySecurityNotice(
                InAppNotificationType.SECURITY_PHONE_CHANGED, user.getId(), maskedPhone, clock.instant());
        if (user.hasConfirmedEmail()) {
            mailAfterCommit(user.getEmail(), ContactChangeKind.PHONE, maskedPhone);
        }
    }

    /**
     * Call after the new email is confirmed, inside the changing transaction.
     *
     * @param previousConfirmedEmail the address confirmed BEFORE this change, {@code null} on a first add
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void emailChanged(UUID userId, String previousConfirmedEmail, String newEmail) {
        String maskedEmail = ContactMask.email(newEmail);
        inAppNotificationService.notifySecurityNotice(
                InAppNotificationType.SECURITY_EMAIL_CHANGED, userId, maskedEmail, clock.instant());
        if (previousConfirmedEmail != null) {
            mailAfterCommit(previousConfirmedEmail, ContactChangeKind.EMAIL, maskedEmail);
        }
    }

    /**
     * B689 (D7) — the provider email was released and no email is left: feed row with no value (+ push), mail to the
     * address being left. Inside the releasing transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void emailRemoved(UUID userId, String previousConfirmedEmail) {
        inAppNotificationService.notifySecurityNotice(
                InAppNotificationType.SECURITY_EMAIL_CHANGED, userId, null, clock.instant());
        if (previousConfirmedEmail != null) {
            mailAfterCommit(previousConfirmedEmail, ContactChangeKind.EMAIL, null);
        }
    }

    /**
     * B689 (D16) — too many wrong passwords at the identity step-up ended every session: feed row (+ push), mail to
     * the confirmed email when there is one. Runs in its own transaction, after the session end committed.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void stepUpLockout(UUID userId) {
        inAppNotificationService.notifySecurityNotice(
                InAppNotificationType.SECURITY_STEP_UP_LOCKOUT, userId, null, clock.instant());
        userRepository.findConfirmedEmailById(userId)
                .ifPresent(to -> mailAfterCommit(to, ContactChangeKind.STEP_UP_LOCKOUT, null));
    }

    /**
     * Phase 772 (D11) — a new Telegram link of the account, inside the linking transaction: feed row (+ push), and for
     * a confirmed email its OWN outbox row, so neither a full queue nor a restart loses the mail. Never SMS/Telegram.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void telegramLinked(UUID userId) {
        inAppNotificationService.notifySecurityNotice(
                InAppNotificationType.SECURITY_TELEGRAM_LINKED, userId, null, clock.instant());
        if (userRepository.findConfirmedEmailById(userId).isPresent()) {
            notificationOutboxService.enqueueTelegramLinkedEmail(userId);
        }
    }

    /**
     * Phone-first hardening (AUTH-D26 a) — after a successful password reset, inside the resetting transaction: the
     * feed row (+ push to the account's device tokens; a reset revokes refresh tokens only) always, the email after
     * commit to the confirmed email when there is one. Never an SMS, never a code, no contact value.
     *
     * <p>B673 (D9, AUTH-118): a reset KEEPS the linked identities, so the email also lists them (provider + masked
     * provider email) and points to «Налаштування — Вхід і безпека»; it carries no action link, the email is never an
     * unlink credential. The in-app / push one-tap «Це не я — відключити» per provider is resolved when the feed row is
     * read ({@code NotificationViewAssembler}), from the identities still linked then.
     *
     * @param identities the account's linked identities, empty for a password-only account
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void passwordReset(User user, List<UserIdentity> identities) {
        inAppNotificationService.notifySecurityNotice(
                InAppNotificationType.SECURITY_PASSWORD_RESET, user.getId(), null, clock.instant());
        if (user.hasConfirmedEmail()) {
            mailPasswordReset(user, linkedProvidersLine(identities));
        }
    }

    /** Phase 772 (D29) — a reset keeps the Telegram link, so the mail names it while the app can switch it off. */
    private void mailPasswordReset(User user, String providers) {
        if (!telegramProperties.appSettingsLive() || !telegramRules.linked(user.getId())) {
            mailAfterCommit(user.getEmail(), ContactChangeKind.PASSWORD, providers);
            return;
        }
        String to = user.getEmail();
        AfterCommitHandOff.submit(emailExecutor,
                () -> emailNotificationService.sendPasswordChangedWithTelegramEmail(to, providers),
                log, "contact-changed email");
    }

    /** «Google o***@gmail.com, Apple ***» in provider order, or {@code null} when nothing is linked. */
    static String linkedProvidersLine(List<UserIdentity> identities) {
        if (identities == null || identities.isEmpty()) {
            return null;
        }
        return identities.stream()
                .sorted(Comparator.comparing(UserIdentity::getProvider))
                .map(identity -> maskedProviderContact(identity.getProvider(), identity.getEmail()))
                .collect(Collectors.joining(", "));
    }

    /**
     * B672 (D14, AUTH-117, R-BS1) — a sign-in provider was linked to an EXISTING account (link-login; B673's Settings
     * link). Inside the linking transaction: the feed row (+ push) always, the email after commit to the confirmed
     * email when there is one. Never an SMS (AUTH-D10). The notice names the provider, the MASKED provider email and
     * the time. Sign-up and invite accept create new accounts and send none.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void identityLinked(User user, SocialProvider provider, String providerEmail) {
        identityNotice(user, InAppNotificationType.SECURITY_IDENTITY_LINKED, ContactChangeKind.IDENTITY_LINKED,
                provider, providerEmail);
    }

    /** B672 (D14) — as {@link #identityLinked}, after a provider was unlinked (B673). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void identityUnlinked(User user, SocialProvider provider, String providerEmail) {
        identityNotice(user, InAppNotificationType.SECURITY_IDENTITY_UNLINKED, ContactChangeKind.IDENTITY_UNLINKED,
                provider, providerEmail);
    }

    private void identityNotice(User user, InAppNotificationType type, ContactChangeKind kind,
                                SocialProvider provider, String providerEmail) {
        Instant now = clock.instant();
        String masked = maskedProviderContact(provider, providerEmail);
        inAppNotificationService.notifySecurityNotice(type, user.getId(), masked, now);
        if (user.hasConfirmedEmail()) {
            String at = KYIV_TIME.format(now.atZone(KYIV));
            // B689 (D7): the recipient is fixed now — the email may change before the mail is sent.
            String to = user.getEmail();
            AfterCommitHandOff.submit(emailExecutor,
                    () -> emailNotificationService.sendContactChangedEmail(to, kind, masked, at),
                    log, "contact-changed email");
        }
    }

    /** «Google o***@gmail.com»; when the provider sent no email «Google ***» (the CHECK needs the mask marker). */
    static String maskedProviderContact(SocialProvider provider, String providerEmail) {
        String name = provider == SocialProvider.APPLE ? "Apple" : "Google";
        String maskedEmail = ContactMask.email(providerEmail);
        return name + " " + (maskedEmail == null ? MASK_ONLY : maskedEmail);
    }

    private void mailAfterCommit(String to, ContactChangeKind kind, String maskedNewValue) {
        AfterCommitHandOff.submit(emailExecutor,
                () -> emailNotificationService.sendContactChangedEmail(to, kind, maskedNewValue),
                log, "contact-changed email");
    }
}
