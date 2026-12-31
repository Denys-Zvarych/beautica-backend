package com.beautica.notification.inapp.push;

/**
 * The ONE shared expected-copy fixture for the B516 (AUTH-D19) account security notice, per channel: push title + body
 * and the email subject + support line. The masked value never reaches the lock screen (NTF-D01). Tests take expected copy from here, never a re-typed literal, so a copy change
 * breaks in one place. Values are written out on purpose (not read from the renderers): an assertion against the
 * renderer's own constant would pass whatever the renderer says. Titles mirror the mobile ARB (M517).
 */
public final class SecurityNoticeExpectedCopy {

    /** Push / feed title of {@code SECURITY_PHONE_CHANGED}. */
    public static final String PUSH_TITLE_PHONE = "Номер телефону змінено";

    /** Push / feed title of {@code SECURITY_EMAIL_CHANGED}. */
    public static final String PUSH_TITLE_EMAIL = "Email для сповіщень змінено";

    /** Push / feed title of {@code SECURITY_STEP_UP_LOCKOUT} (B689). */
    public static final String PUSH_TITLE_STEP_UP_LOCKOUT = "Забагато невдалих спроб пароля";

    /** Lock-screen body of {@code SECURITY_STEP_UP_LOCKOUT}. */
    public static final String PUSH_BODY_STEP_UP_LOCKOUT = "Усі сеанси завершено — увійдіть знову.";

    /** Email subject of the step-up lockout notice. */
    public static final String EMAIL_SUBJECT_STEP_UP_LOCKOUT = "Beautica: забагато невдалих спроб пароля";

    /** Push / feed title of {@code SECURITY_TELEGRAM_LINKED} (phase 772 D11). */
    public static final String PUSH_TITLE_TELEGRAM_LINKED = "Telegram підключено";

    /** Email body of the Telegram-connected notice; the support line follows it. */
    public static final String EMAIL_BODY_TELEGRAM_LINKED = "До вашого акаунта Beautica підключено Telegram: "
            + "сповіщення про ваші записи надходитимуть і туди. Щоб вимкнути, надішліть /stop боту. Якщо це не ви, "
            + "змініть номер телефону в застосунку: Налаштування → Вхід і безпека. Telegram одразу вимкнеться.";

    /** Email subject of the Telegram-connected notice. */
    public static final String EMAIL_SUBJECT_TELEGRAM_LINKED = "Beautica: Telegram підключено";

    /** The AUTH-D19 line closing every channel's notice. */
    public static final String SUPPORT_LINE = "Якщо це не ви — зверніться в підтримку.";

    /** Push / feed title of {@code SECURITY_PASSWORD_RESET} (AUTH-D26 a). */
    public static final String PUSH_TITLE_PASSWORD = "Пароль змінено";

    /** Lock-screen body of {@code SECURITY_PASSWORD_RESET}: it names no contact, so the full sentence fits. */
    public static final String PUSH_BODY_PASSWORD =
            "Пароль до вашого акаунта змінено. Якщо це не ви — зверніться в підтримку.";

    /** Email subject after a password reset (sent to the confirmed email). */
    public static final String EMAIL_SUBJECT_PASSWORD = "Beautica: пароль змінено";

    /** Email subject after a phone change (sent to the confirmed email). */
    public static final String EMAIL_SUBJECT_PHONE = "Beautica: номер телефону змінено";

    /** Email subject after an email change (sent to the PREVIOUS confirmed email). */
    public static final String EMAIL_SUBJECT_EMAIL = "Beautica: email для сповіщень змінено";

    /** Push / feed title of {@code SECURITY_IDENTITY_LINKED} (B672 D14); the mobile ARB copies it byte for byte. */
    public static final String PUSH_TITLE_IDENTITY_LINKED = "Додано спосіб входу";

    /** Push / feed title of {@code SECURITY_IDENTITY_UNLINKED} (B672 D14). */
    public static final String PUSH_TITLE_IDENTITY_UNLINKED = "Спосіб входу відключено";

    /** Email subject after a sign-in provider was linked (sent to the confirmed email). */
    public static final String EMAIL_SUBJECT_IDENTITY_LINKED = "Beautica: додано спосіб входу";

    /** Email subject after a sign-in provider was unlinked. */
    public static final String EMAIL_SUBJECT_IDENTITY_UNLINKED = "Beautica: спосіб входу відключено";

    /** The Settings section the identity notice email points to (B672 D14). */
    public static final String EMAIL_IDENTITY_SETTINGS_POINTER = "«Налаштування — Вхід і безпека»";

    /** The recovery pointer of the identity notice email (B672 D14). */
    public static final String EMAIL_IDENTITY_FORGOT_POINTER = "«Забули пароль?»";

    /** B673 (D9, AUTH-118) — the app route a reset notice's «Це не я — відключити» action opens; the provider name follows. */
    public static final String UNLINK_ACTION_PATH_PREFIX = "/settings/sign-in-methods?unlink=";

    /** B673 (D9) — the provider label the reset email's «linked providers» line starts with, for Google. */
    public static final String RESET_EMAIL_PROVIDER_GOOGLE = "Google";

    /** B673 (D9) — the provider label the reset email's «linked providers» line uses for Apple. */
    public static final String RESET_EMAIL_PROVIDER_APPLE = "Apple";

    /** B673 (D9) — the Settings section name the reset email's unlink hint points to (the bare section, not the identity-notice «Налаштування — …» pointer). */
    public static final String RESET_EMAIL_SETTINGS_SECTION = "Вхід і безпека";

    /** B673 (D9) — the unlink action's path for one provider ({@code /settings/sign-in-methods?unlink=GOOGLE}). */
    public static String unlinkActionPath(String providerName) {
        return UNLINK_ACTION_PATH_PREFIX + providerName;
    }

    /** Email heading of the notice that the notifications email was removed (B689 D7); there is no push for it. */
    public static final String EMAIL_HEADING_EMAIL_REMOVED = "Email для сповіщень видалено";

    /** Email body line after the notifications email was removed. */
    public static final String EMAIL_BODY_EMAIL_REMOVED =
            "Email для сповіщень вашого облікового запису Beautica видалено.";

    /** Email body line after a password reset (the support line follows in its own row). */
    public static final String EMAIL_BODY_PASSWORD = "Пароль до вашого акаунта змінено.";

    /** Label of the password-reset email row naming the linked sign-in providers; absent without any. */
    public static final String EMAIL_BODY_PASSWORD_LINKED_METHODS =
            "До вашого облікового запису підключено способи входу:";

    /** Email body line introducing the masked new phone. */
    public static final String EMAIL_BODY_PHONE = "Новий номер вашого облікового запису Beautica:";

    /** Email body line introducing the masked new notifications email. */
    public static final String EMAIL_BODY_EMAIL = "Новий email для сповіщень вашого облікового запису Beautica:";

    /** Email body line introducing a linked sign-in provider. */
    public static final String EMAIL_BODY_IDENTITY_LINKED =
            "До вашого облікового запису Beautica додано спосіб входу:";

    /** Email body line introducing an unlinked sign-in provider. */
    public static final String EMAIL_BODY_IDENTITY_UNLINKED =
            "З вашого облікового запису Beautica відключено спосіб входу:";

    private SecurityNoticeExpectedCopy() {
    }

    /** Lock-screen body of both types: the support line only (NTF-D01 — no phone / email, masked or not). */
    public static final String PUSH_BODY = SUPPORT_LINE;
}
