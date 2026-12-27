package com.beautica.notification;

/**
 * The ONE shared expected copy for the master-removed, notification-email code and provider-side move / cancel e-mails
 * (sibling of {@link ClientReceiptEmailExpectedCopy}). Values are written out on purpose, never read from
 * {@code EmailNotificationService} or the templates.
 */
public final class EmailContentExpectedCopy {

    public static final String SALON_MASTER_REMOVED_SUBJECT =
            "Майстра більше немає в салоні — ваше бронювання скасовано";
    public static final String SALON_MASTER_REMOVED_TITLE = "Майстра більше немає в салоні";
    public static final String SALON_MASTER_REMOVED_BODY =
            "На жаль, майстер, який мав прийняти вас, більше не працює в цьому салоні. "
                    + "Ваше бронювання скасовано і не буде виконано.";
    public static final String SALON_MASTER_REMOVED_LAST_LINE =
            "Спробуйте обрати іншого майстра в цьому салоні або на Beautica.";

    public static final String INDEPENDENT_REMOVED_SUBJECT =
            "Майстер більше не приймає — ваше бронювання скасовано";
    public static final String INDEPENDENT_REMOVED_TITLE = "Майстер більше не приймає";
    public static final String INDEPENDENT_REMOVED_BODY =
            "На жаль, майстер, який мав прийняти вас, більше не приймає клієнтів у Beautica. "
                    + "Ваше бронювання скасовано і не буде виконано.";
    public static final String INDEPENDENT_REMOVED_LAST_LINE = "Спробуйте обрати іншого майстра на Beautica.";
    public static final String BADGE_PREFIX = "✕ ";

    public static final String NOTIFICATION_CODE_BODY =
            "Введіть цей код у застосунку Beautica, щоб підтвердити email для сповіщень.";
    public static final String NOTIFICATION_CODE_FOOTER =
            "Якщо ви не вказували цей email у Beautica, проігноруйте цей лист.";
    public static final String REGISTRATION_CODE_BODY =
            "Введіть цей код у застосунку Beautica, щоб завершити реєстрацію.";
    public static final String REGISTRATION_CODE_FOOTER =
            "Якщо ви не реєструвалися в Beautica, проігноруйте цей лист.";

    public static final String SALON_CLOSED_SUBJECT = "Салон закрито — ваше бронювання скасовано";

    public static final String PROVIDER_CANCEL_LEAD = "На жаль, ваше бронювання скасовано.";
    public static final String DATE_ROW_LABEL = "Дата та час";

    /** The subject row label of the support-contact e-mail; the row is absent without a subject. */
    public static final String SUPPORT_SUBJECT_ROW_LABEL = "Тема:";

    private EmailContentExpectedCopy() {
    }

    /** The visible markup: HTML comments dropped, whitespace collapsed. */
    public static String visible(String html) {
        return html.replaceAll("(?s)<!--.*?-->", "").replaceAll("\\s+", " ");
    }
}
