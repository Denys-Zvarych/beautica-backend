package com.beautica.moderation;

/**
 * The ONE shared expected copy for the conditional blocks of the content-report support e-mail (phase 414). Values are
 * written out on purpose, never read from {@code templates/email/content-report.html}.
 */
public final class ContentReportEmailExpectedCopy {

    /** The banner of a report burst against one provider. */
    public static final String BURST_BANNER = "Сплеск скарг на цього надавача. "
            + "Автоприховування для цих скарг призупинено до рішення підтримки.";

    /** The notice under an auto-hidden review. */
    public static final String HIDDEN_PENDING_NOTICE = "Відгук автоматично приховано до рішення підтримки.";

    /** The placeholder of a rating-only review. */
    public static final String NO_TEXT = "Без тексту";

    /** The REMOVE button of a profile report: it only confirms the report. */
    public static final String PROFILE_CONFIRM_BUTTON = "Підтвердити скаргу";

    private ContentReportEmailExpectedCopy() {
    }
}
