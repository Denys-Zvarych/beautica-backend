package com.beautica.notification.service;

import com.beautica.notification.inapp.push.SecurityNoticeExpectedCopy;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.javamail.JavaMailSender;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("EmailNotificationService.sendContactChangedEmail — the AUTH-D19 security-notice email (B516)")
class ContactChangedEmailTest {

    @Mock private JavaMailSender mailSender;

    private EmailNotificationService service;
    private MimeMessage message;

    @BeforeEach
    void setUp() {
        var resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        service = new EmailNotificationService(mailSender, engine, "noreply@beautica.app");
        message = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(message);
    }

    private String renderedHtml() throws Exception {
        message.saveChanges();
        var out = new ByteArrayOutputStream();
        message.writeTo(out);
        return decoded((MimeMultipart) message.getContent());
    }

    private static String decoded(MimeMultipart multipart) throws Exception {
        var html = new StringBuilder();
        for (int i = 0; i < multipart.getCount(); i++) {
            Object content = multipart.getBodyPart(i).getContent();
            if (content instanceof MimeMultipart nested) {
                html.append(decoded(nested));
            } else if (content instanceof String text) {
                html.append(text);
            }
        }
        return html.toString();
    }

    @Test
    @DisplayName("a phone-change email carries the phone subject, the masked new number and the support line")
    void should_renderMaskedPhoneAndSupportLine_when_phoneChanged() throws Exception {
        service.sendContactChangedEmail("olena@beautica.test", ContactChangeKind.PHONE, "+380*****4567");

        verify(mailSender).send(message);
        assertThat(message.getSubject()).isEqualTo(SecurityNoticeExpectedCopy.EMAIL_SUBJECT_PHONE);
        String html = renderedHtml();
        assertThat(html).contains("+380*****4567").contains(SecurityNoticeExpectedCopy.SUPPORT_LINE);
        assertThat(new String(html.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8))
                .doesNotContainPattern("\\b\\d{6}\\b");
    }

    @Test
    @DisplayName("an email-change email carries the email subject and the masked new address")
    void should_renderMaskedEmail_when_emailChanged() throws Exception {
        service.sendContactChangedEmail("old@beautica.test", ContactChangeKind.EMAIL, "n***@beautica.test");

        assertThat(message.getSubject()).isEqualTo(SecurityNoticeExpectedCopy.EMAIL_SUBJECT_EMAIL);
        assertThat(renderedHtml()).contains("n***@beautica.test").contains(SecurityNoticeExpectedCopy.SUPPORT_LINE);
    }

    @Test
    @DisplayName("should_renderPasswordNoticeWithoutValueOrCode_when_passwordReset")
    void should_renderPasswordNoticeWithoutValueOrCode_when_passwordReset() throws Exception {
        service.sendContactChangedEmail("olena@beautica.test", ContactChangeKind.PASSWORD, null);

        assertThat(message.getSubject()).isEqualTo(SecurityNoticeExpectedCopy.EMAIL_SUBJECT_PASSWORD);
        String html = renderedHtml();
        assertThat(html).contains("Пароль змінено").contains("Пароль до вашого акаунта змінено.")
                .contains(SecurityNoticeExpectedCopy.SUPPORT_LINE)
                .doesNotContain("Новий номер").doesNotContain("+380*****4567")
                .doesNotContainPattern("\\b\\d{6}\\b");
    }

    @Test
    @DisplayName("D9 (AUTH-118): a reset email lists every masked provider and points at «Вхід і безпека», with no unlink link and no code")
    void should_renderProvidersWithoutActionLink_when_passwordResetWithLinkedIdentities() throws Exception {
        // exactly what ContactChangeNotifier#linkedProvidersLine passes for a user with Google (email) + Apple (no email)
        String google = SecurityNoticeExpectedCopy.RESET_EMAIL_PROVIDER_GOOGLE + " o***@gmail.com";
        String apple = SecurityNoticeExpectedCopy.RESET_EMAIL_PROVIDER_APPLE + " ***";
        service.sendContactChangedEmail("olena@beautica.test", ContactChangeKind.PASSWORD,
                google + ", " + apple);

        String html = renderedHtml();
        assertThat(html).contains(google).contains(apple).contains(SecurityNoticeExpectedCopy.RESET_EMAIL_SETTINGS_SECTION)
                .doesNotContain("?unlink=").doesNotContain("Це не я — відключити").doesNotContain("unlink=")
                .doesNotContain("href=")
                .doesNotContainPattern("\\b\\d{6}\\b");
    }

    @Test
    @DisplayName("an identity-linked email carries the linked subject, provider + masked email, the time, and both pointers (D14)")
    void should_renderProviderMaskAndPointers_when_identityLinked() throws Exception {
        service.sendContactChangedEmail("olena@beautica.test", ContactChangeKind.IDENTITY_LINKED,
                "Google o***@gmail.com", "20.12.2026 12:00");

        assertThat(message.getSubject()).isEqualTo(SecurityNoticeExpectedCopy.EMAIL_SUBJECT_IDENTITY_LINKED);
        assertThat(renderedHtml()).contains("Google o***@gmail.com").contains("20.12.2026 12:00")
                .contains(SecurityNoticeExpectedCopy.EMAIL_IDENTITY_SETTINGS_POINTER)
                .contains(SecurityNoticeExpectedCopy.EMAIL_IDENTITY_FORGOT_POINTER);
    }

    @Test
    @DisplayName("an identity-unlinked email carries the unlinked subject and the provider mask, with no email-change body")
    void should_renderUnlinkedSubject_when_identityUnlinked() throws Exception {
        service.sendContactChangedEmail("olena@beautica.test", ContactChangeKind.IDENTITY_UNLINKED, "Google ***",
                "20.12.2026 12:00");

        assertThat(message.getSubject()).isEqualTo(SecurityNoticeExpectedCopy.EMAIL_SUBJECT_IDENTITY_UNLINKED);
        assertThat(renderedHtml()).contains("Google ***")
                .contains(SecurityNoticeExpectedCopy.EMAIL_IDENTITY_SETTINGS_POINTER);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = ContactChangeKind.class,
            names = {"IDENTITY_LINKED", "IDENTITY_UNLINKED"})
    @DisplayName("an identity notice asks to contact support exactly once")
    void should_mentionSupportOnce_when_identityNotice(ContactChangeKind kind) throws Exception {
        service.sendContactChangedEmail("olena@beautica.test", kind, "Google o***@gmail.com", "20.12.2026 12:00");

        String html = com.beautica.notification.EmailContentExpectedCopy.visible(renderedHtml());

        assertThat(html.split("зверніться в підтримку", -1)).hasSize(2);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = ContactChangeKind.class,
            names = {"IDENTITY_LINKED", "IDENTITY_UNLINKED"}, mode = org.junit.jupiter.params.provider.EnumSource.Mode.EXCLUDE)
    @DisplayName("every other notice keeps the common support line, once")
    void should_keepCommonSupportLine_when_otherKind(ContactChangeKind kind) throws Exception {
        service.sendContactChangedEmail("olena@beautica.test", kind, "+380*****4567");

        String html = com.beautica.notification.EmailContentExpectedCopy.visible(renderedHtml());

        assertThat(html.split(java.util.regex.Pattern.quote(SecurityNoticeExpectedCopy.SUPPORT_LINE), -1)).hasSize(2);
    }

    // ── phase 772: D28 and D29 ─────────────────────────────────────────────

    /** SHA-256 of the mails as they were rendered before phase 772 part 2c. */
    private static final String TELEGRAM_LINKED_BEFORE_D28 =
            "5193cfdb18a9a9c1653854b7bf9ab490622e52cf6ccfe14392e9e854e74a0caf";
    private static final String PASSWORD_BEFORE_D29 =
            "5af8f0a799a81fe9d7b91a6cde94d9937b4dc4cb13e2af9a4247a822e59c4634";
    private static final String PASSWORD_WITH_PROVIDERS_BEFORE_D29 =
            "de48302ce72812d7984b6956999e1193c2aa44c147939287d57b7f606026574a";
    private static final String APP_SETTINGS_TEXT = "До вашого акаунта Beautica підключено Telegram: сповіщення про "
            + "ваші записи надходитимуть і туди. Вимкнути можна в застосунку: Налаштування → Сповіщення в Telegram. "
            + "Якщо це не ви, вимкніть його там і перевірте, чи номер телефону в розділі «Вхід і безпека» досі ваш.";
    private static final String STILL_LINKED_LINE = "Telegram-сповіщення підключено до вашого акаунта. Якщо це не ви, "
            + "вимкніть: Налаштування → Сповіщення в Telegram.";

    private String sha256OfHtml() throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(renderedHtml().getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("D28 off: the Telegram-connected mail is byte-identical to today's")
    void should_keepTelegramMailByteIdentical_when_appSettingsNotLive() throws Exception {
        service.sendTelegramLinkedEmail("a@beautica.test", false);

        assertThat(sha256OfHtml()).isEqualTo(TELEGRAM_LINKED_BEFORE_D28);
    }

    @Test
    @DisplayName("D28 on: the mail names the app settings, keeps the support line, and never asks for /stop")
    void should_nameAppSettings_when_appSettingsLive() throws Exception {
        service.sendTelegramLinkedEmail("a@beautica.test", true);

        assertThat(renderedHtml()).contains(APP_SETTINGS_TEXT).contains(SecurityNoticeExpectedCopy.SUPPORT_LINE)
                .doesNotContain("/stop");
    }

    @Test
    @DisplayName("D29: the password mail without a Telegram link is byte-identical to today's")
    void should_keepPasswordMailByteIdentical_when_noTelegramLine() throws Exception {
        service.sendContactChangedEmail("a@beautica.test", ContactChangeKind.PASSWORD, null);

        assertThat(sha256OfHtml()).isEqualTo(PASSWORD_BEFORE_D29);
    }

    @Test
    @DisplayName("D29: the same with linked sign-in providers")
    void should_keepPasswordMailByteIdentical_when_providersAndNoTelegramLine() throws Exception {
        service.sendContactChangedEmail("a@beautica.test", ContactChangeKind.PASSWORD, "Google o***@gmail.com");

        assertThat(sha256OfHtml()).isEqualTo(PASSWORD_WITH_PROVIDERS_BEFORE_D29);
    }

    @Test
    @DisplayName("D29: one more line for an account that still has Telegram connected")
    void should_addTelegramLine_when_telegramStillLinked() throws Exception {
        service.sendPasswordChangedWithTelegramEmail("a@beautica.test", null);

        assertThat(message.getSubject()).isEqualTo("Beautica: пароль змінено");
        assertThat(renderedHtml()).contains("Пароль до вашого акаунта змінено.").contains(STILL_LINKED_LINE)
                .contains(SecurityNoticeExpectedCopy.SUPPORT_LINE);
    }
}
