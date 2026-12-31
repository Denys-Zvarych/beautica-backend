package com.beautica.notification.inapp.push;

import com.beautica.auth.Role;
import com.beautica.common.TimeZones;
import com.beautica.notification.inapp.dto.ModeratedContentKind;
import com.beautica.notification.inapp.dto.NotificationParams;
import com.beautica.notification.inapp.entity.InAppNotificationType;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Ukrainian lock-screen copy for the Android push of one in-app feed row (phase 339, D5/D6).
 *
 * <p>Server-side because Android shows the {@code notification} block itself while the app is
 * killed, so the mobile ARB can never be consulted. Titles mirror
 * {@code beautica-mobile/lib/l10n/app_uk.arb} ({@code notificationTitle*}); bodies follow
 * {@code NotificationCopy.body} (provider leads with the client, client leads with the service), so
 * the feed row and the lock screen read the same.
 *
 * <p><b>Allowed in a body:</b> the counterpart display name, the first service name (+N), the Kyiv
 * start time, and the invitee name + role. <b>Never:</b> a booking note, a
 * phone, an e-mail — this class reads no contact field of {@link NotificationParams} (its B516 {@code maskedContact}
 * is for the in-app feed only), and
 * reads nothing else.
 *
 * <p>{@link #title} is an exhaustive {@code switch} over {@link InAppNotificationType} with no
 * {@code default}, so adding an enum value fails compilation here until its copy is written.
 */
public final class PushCopy {

    /** Shown when the recipient lost access or any param the template needs is missing. */
    static final String GENERIC_BODY = "Відкрийте застосунок, щоб переглянути деталі";

    /** Whether {@link #body} had to fall back: something the template needs is missing. */
    public static boolean isGenericBody(String body) {
        return GENERIC_BODY.equals(body);
    }

    /**
     * Cap for every name that reaches a lock screen. Counterpart names can be guest-controlled
     * (an unauthenticated LINK booking sets the client name a provider sees) and the dispatcher
     * cannot tell a guest from a registered client, so the tighter cap applies to all names.
     */
    private static final int MAX_NAME_LENGTH = 40;

    private static final String[] WEEKDAYS = {"пн", "вт", "ср", "чт", "пт", "сб", "нд"};
    private static final String[] MONTHS_GENITIVE = {
        "січня", "лютого", "березня", "квітня", "травня", "червня",
        "липня", "серпня", "вересня", "жовтня", "листопада", "грудня"
    };

    /**
     * Control (Cc) and format (Cf: bidi, zero-width, BOM, soft hyphen) characters — except U+200D
     * (ZWJ), which joins multi-codepoint emoji; U+FE0F (VS16) is Mn, so Cf stripping never touches it.
     */
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cc}\\p{Cf}&&[^\\u200D]]");

    /** Unicode-aware whitespace: ASCII {@code \s}, NBSP and every Z* separator (incl. U+2028/2029), NEL. */
    private static final Pattern WHITESPACE = Pattern.compile("[\\p{Z}\\s\\u0085]+");

    /** Dot-like separators; after NFKC the full-width/half-width forms fold to {@code .}/{@code 。}. */
    private static final String DOT = "[.。．｡]";

    /**
     * {@link #DOT} plus the middle dots U+00B7 and U+2027 (NFKC leaves both alone), which render like a
     * dot, so {@code evil·com} / {@code evil‧com} must not dodge the filter. Used ONLY for the tight
     * shape (no whitespace before the dot): a SPACED middle dot is a legitimate separator
     * ({@code Анна · Марія}) and must not wipe a real name, so the spaced shape keeps plain {@link #DOT}.
     * Documented trade-off: a name glued with a middle dot and no spaces ({@code Анна·Марія}) is removed.
     */
    private static final String TIGHT_DOT = "[.。．｡·‧]";

    /** Raw-input cap (code points) applied BEFORE NFKC/regex work, bounding the cost of a hostile name. */
    private static final int MAX_RAW_LENGTH = 255;

    /** One letter or digit of any script. */
    private static final String ALNUM = "[\\p{L}\\p{N}]";

    /**
     * URL-like tokens a stranger could plant in a name — a GENERIC shape rule, not a TLD list, so
     * {@code evil.app}, {@code bit.ly}, {@code x.shop}, {@code сайт.укр} and {@code evil。com} all fall.
     * The whole whitespace-delimited token is removed so surrounding punctuation
     * ({@code (evil.com)}) goes with it. Stripped shapes:
     * <ol>
     *   <li>anything with {@code ://}, or a {@code www.} host;</li>
     *   <li><b>tight</b>: a letter/digit, a dot-like char, then 2+ letters (any script) with nothing in
     *       between — {@code evil.app}, {@code x.shop}, {@code О.Коваленко};</li>
     *   <li><b>space before the dot</b>: {@code evil . com}, {@code evil .com} (whitespace is already
     *       collapsed to single spaces when this runs);</li>
     *   <li>a dotted IPv4 quad.</li>
     * </ol>
     * <b>Survives on purpose:</b> a dot FOLLOWED by a space — an initial or abbreviation
     * ({@code Олена К.}, {@code Олена К. Коваленко}, {@code St. John}) — and a trailing initial
     * ({@code Олена К.}: nothing after the dot). A dot needs 2+ letters directly after it, or a space
     * BEFORE it, to count as a host; hyphens and apostrophes ({@code Анна-Марія}, {@code O'Neil})
     * never matter. Documented trade-off: an initial glued to a surname without a space
     * ({@code О.Коваленко}) reads as a host and is removed — the body then falls back to the generic text
     * if nothing else is left.
     */
    private static final Pattern URL_LIKE = Pattern.compile(
            "\\S*(?://|\\bwww\\.)\\S*"
                    + "|\\S*" + ALNUM + TIGHT_DOT + "\\p{L}{2,}\\S*"
                    + "|\\S*" + ALNUM + "\\s+" + DOT + "\\s*\\p{L}{2,}\\S*"
                    + "|\\S*\\d{1,3}(?:\\.\\d{1,3}){3}\\S*",
            Pattern.CASE_INSENSITIVE);

    private PushCopy() {
    }

    public static String title(InAppNotificationType type, boolean clientRecipient) {
        return switch (type) {
            // B527 (NTF-67): an attached guest / walk-in booking also reaches the client (copy must equal the mobile ARB title).
            case BOOKING_CREATED -> clientRecipient ? "Вас записано" : "Новий запис";
            case BOOKING_CANCELLED_BY_CLIENT -> "Клієнт скасував запис";
            case BOOKING_DECLINED -> clientRecipient ? "Ваш запис скасовано" : "Запис скасовано";
            case BOOKING_NOT_COMPLETED -> "Візит позначено як непроведений";
            case BOOKING_RESCHEDULED -> clientRecipient ? "Ваш запис перенесено" : "Запис перенесено";
            case REVIEW_REQUESTED -> "Як пройшов візит? Залиште відгук";
            case BOOKING_CANCELLED_SALON_CLOSED -> "Салон закрито, запис скасовано";
            case BOOKING_CANCELLED_MASTER_REMOVED -> "Майстер більше не приймає, запис скасовано";
            case REVIEW_RECEIVED -> "Новий відгук";
            case INVITE_ACCEPTED -> "Новий учасник команди";
            // Phase 372 — must equal the mobile ARB titles (phase 412 l10n table).
            case CATEGORY_REQUEST_APPROVED -> "Категорію схвалено";
            case CATEGORY_REQUEST_REJECTED -> "Категорію відхилено";
            case SERVICE_TYPE_SUGGESTION_APPROVED -> "Тип послуги схвалено";
            case SERVICE_TYPE_SUGGESTION_REJECTED -> "Тип послуги відхилено";
            // Phase 415 — push stays dark until release; the feed copy lives in the mobile ARB (phase 428).
            case REPORT_CONTENT_REMOVED, REPORT_NO_VIOLATION, REPORT_REVIEWED -> "Скаргу розглянуто";
            case CONTENT_REMOVED -> "Вміст видалено";
            case REVIEW_ABOUT_YOU_REMOVED -> "Відгук видалено";
            // Phase 495 — must equal the mobile ARB notificationTitleBookingReminder (M497).
            case BOOKING_REMINDER -> "Нагадування про візит";
            // B516 (AUTH-D19) — must equal the mobile ARB titles (M517).
            case SECURITY_PHONE_CHANGED -> "Номер телефону змінено";
            case SECURITY_EMAIL_CHANGED -> "Email для сповіщень змінено";
            // AUTH-D26 (a) — the mobile ARB title must match (mobile follow-up).
            case SECURITY_PASSWORD_RESET -> "Пароль змінено";
            // B672 (D14, AUTH-117) — the mobile ARB titles must match (M677).
            case SECURITY_IDENTITY_LINKED -> "Додано спосіб входу";
            case SECURITY_IDENTITY_UNLINKED -> "Спосіб входу відключено";
            // B689 (D16) — the mobile ARB title must match (M690).
            case SECURITY_STEP_UP_LOCKOUT -> "Забагато невдалих спроб пароля";
            // Phase 772 (D11) — the mobile ARB title must match (M775).
            case SECURITY_TELEGRAM_LINKED -> "Telegram підключено";
        };
    }

    /**
     * One body line from the params the READ API resolved for this recipient. {@code params == null}
     * (the recipient lost access / the referent is gone) or any missing field the template needs
     * yields {@link #GENERIC_BODY} — never a half-filled sentence, never a name. Without a clock a
     * {@code BOOKING_REMINDER} reads its visit day as the short date (never a relative word that could be wrong).
     */
    public static String body(InAppNotificationType type, boolean clientRecipient, NotificationParams params) {
        return body(type, clientRecipient, params, null);
    }

    /**
     * As {@link #body(InAppNotificationType, boolean, NotificationParams)}, with the push-time clock the
     * {@code BOOKING_REMINDER} day word is computed against (Kyiv calendar date of the visit vs Kyiv today). The
     * clock is read only for that type, so it may be {@code null} for every other one.
     */
    public static String body(InAppNotificationType type, boolean clientRecipient, NotificationParams params,
                              Clock clock) {
        if (params == null) {
            return GENERIC_BODY;
        }
        if (type == InAppNotificationType.INVITE_ACCEPTED) {
            return inviteBody(params);
        }
        if (isRequestDecision(type)) {
            return requestDecisionBody(type, params);
        }
        if (type.isModerationOutcome()) {
            return moderationOutcomeBody(type, params.contentKind());
        }
        if (type.isSecurityNotice()) {
            return securityNoticeBody(type);
        }
        String counterpart = sanitize(params.counterpartName());
        String service = sanitize(params.serviceName());
        Instant startsAt = params.startsAt();
        if (counterpart == null || service == null || startsAt == null) {
            return GENERIC_BODY;
        }
        if (type == InAppNotificationType.BOOKING_REMINDER) {
            return reminderBody(service, startsAt, counterpart, clock);
        }
        String visit = visitLine(type, service, startsAt, params.serviceCount());
        if (clientRecipient) {
            return visit + " — " + counterpart;
        }
        return counterpart + " — " + withMaster(visit, params.masterName());
    }

    /**
     * Phase 772 (D26) — the provider push line without the client's name: service (+N), time and, where the read API
     * resolved one, the performing master. Empty when the service (also after cleaning) or the time is missing.
     */
    public static Optional<String> providerLine(InAppNotificationType type, NotificationParams params) {
        String service = sanitize(params.serviceName());
        Instant startsAt = params.startsAt();
        if (service == null || startsAt == null) {
            return Optional.empty();
        }
        return Optional.of(withMaster(visitLine(type, service, startsAt, params.serviceCount()), params.masterName()));
    }

    private static String visitLine(InAppNotificationType type, String service, Instant startsAt, int serviceCount) {
        String serviceLabel = serviceCount > 1 ? service + " +" + (serviceCount - 1) : service;
        String when = whenLabel(startsAt);
        boolean rescheduled = type == InAppNotificationType.BOOKING_RESCHEDULED;
        return serviceLabel + ", " + (rescheduled ? "новий час: " + when : when);
    }

    private static String withMaster(String line, String masterName) {
        String master = sanitize(masterName);
        return master == null ? line : line + " · майстер " + master;
    }

    private static boolean isRequestDecision(InAppNotificationType type) {
        return switch (type) {
            case CATEGORY_REQUEST_APPROVED, CATEGORY_REQUEST_REJECTED,
                 SERVICE_TYPE_SUGGESTION_APPROVED, SERVICE_TYPE_SUGGESTION_REJECTED -> true;
            default -> false;
        };
    }

    /**
     * Phase 372 — the category / service-type name only (sanitised). The admin's free-text reject
     * reason is deliberately NOT put on the lock screen; it is shown in the in-app feed.
     */
    private static String requestDecisionBody(InAppNotificationType type, NotificationParams params) {
        String category = sanitize(params.categoryName());
        String serviceType = sanitize(params.serviceName());
        return switch (type) {
            case CATEGORY_REQUEST_APPROVED -> category == null ? GENERIC_BODY
                    : "Категорія «" + category + "» тепер доступна для ваших послуг";
            case CATEGORY_REQUEST_REJECTED -> category == null ? GENERIC_BODY
                    : "Запит на категорію «" + category + "» відхилено";
            case SERVICE_TYPE_SUGGESTION_APPROVED -> serviceType == null || category == null ? GENERIC_BODY
                    : "Тип послуги «" + serviceType + "» у категорії «" + category + "» тепер доступний";
            case SERVICE_TYPE_SUGGESTION_REJECTED -> serviceType == null || category == null ? GENERIC_BODY
                    : "Пропозицію типу послуги «" + serviceType + "» (" + category + ") відхилено";
            default -> GENERIC_BODY;
        };
    }

    /** Phase 415 — the locked feed texts (D2); fixed copy only, no UGC. */
    private static String moderationOutcomeBody(InAppNotificationType type, ModeratedContentKind kind) {
        return switch (type) {
            case REPORT_CONTENT_REMOVED -> "Дякуємо! Ми переглянули вашу скаргу, і вміст видалено.";
            case REPORT_NO_VIOLATION -> "Ми переглянули вашу скаргу і не знайшли порушень правил.";
            // REPORT_REVIEWED + PROFILE is only ever a confirmed (ACTIONED) profile report.
            case REPORT_REVIEWED -> kind == ModeratedContentKind.PROFILE
                    ? "Дякуємо! Скаргу підтверджено — ми зв'яжемося з власником профілю."
                    : "Дякуємо! Ми переглянули вашу скаргу.";
            case CONTENT_REMOVED -> contentRemovedBody(kind);
            case REVIEW_ABOUT_YOU_REMOVED -> "Відгук про вас видалено модерацією Beautica: він порушував правила спільноти.";
            default -> GENERIC_BODY;
        };
    }

    /** AUTH-D19 copy line closing every security notice (feed, push and email) except the push of the step-up lockout. */
    public static final String SECURITY_NOTICE_SUPPORT_LINE = "Якщо це не ви — зверніться в підтримку.";

    /**
     * B516 (AUTH-D19) — the lock-screen body is the support line only: NTF-D01 keeps every phone and e-mail (masked or
     * not) off the lock screen, the title says what changed, and the masked new value is shown in the feed
     * ({@code params.maskedContact}) and the email. {@code params} is non-null here (the subject row exists).
     */
    private static String securityNoticeBody(InAppNotificationType type) {
        if (type == InAppNotificationType.SECURITY_STEP_UP_LOCKOUT) {
            return STEP_UP_LOCKOUT_NOTICE_LINE;
        }
        // AUTH-D26 (a): the password notice names no contact value, so its full sentence fits the lock screen.
        return type == InAppNotificationType.SECURITY_PASSWORD_RESET
                ? PASSWORD_RESET_NOTICE_LINE + " " + SECURITY_NOTICE_SUPPORT_LINE
                : SECURITY_NOTICE_SUPPORT_LINE;
    }

    /** AUTH-D26 (a) — the first sentence of the password-reset notice (push and email). */
    public static final String PASSWORD_RESET_NOTICE_LINE = "Пароль до вашого акаунта змінено.";

    /** B689 (D16) — the session-end notice body. */
    public static final String STEP_UP_LOCKOUT_NOTICE_LINE = "Усі сеанси завершено — увійдіть знову.";

    private static String contentRemovedBody(ModeratedContentKind kind) {
        if (kind == ModeratedContentKind.PORTFOLIO_PHOTO) {
            return "Ваше фото видалено через порушення правил спільноти.";
        }
        if (kind == ModeratedContentKind.CLIENT_REVIEW) {
            return "Ваш відгук про клієнта видалено через порушення правил спільноти.";
        }
        return "Ваш відгук видалено через порушення правил спільноти.";
    }

    private static String inviteBody(NotificationParams params) {
        String subject = sanitize(params.subjectName());
        if (subject == null) {
            return GENERIC_BODY;
        }
        String role = params.subjectRole() == Role.SALON_ADMIN ? "адміністратор" : "майстер";
        return subject + " тепер у команді — " + role;
    }

    /**
     * Phase 495 — «Манікюр · завтра о 14:30 — Салон Бута»: the client-only 24 h reminder, Kyiv HH:mm, counterpart last
     * as in every client-side body (NTF-D01). One booking = one service, so no «+N». The day word is relative to the
     * Kyiv date at push time (the 24 h leg also runs at night, so «завтра» is not a given) — see {@link #reminderDay}.
     */
    private static String reminderBody(String service, Instant startsAt, String counterpart, Clock clock) {
        ZonedDateTime kyiv = startsAt.atZone(TimeZones.KYIV);
        return "%s · %s о %02d:%02d — %s".formatted(
                service, reminderDay(kyiv.toLocalDate(), clock), kyiv.getHour(), kyiv.getMinute(), counterpart);
    }

    /**
     * «сьогодні» when the visit's Kyiv date is the Kyiv date now, «завтра» when it is the next one, otherwise (and
     * whenever no clock is given) the short date «вт, 17 листопада» — the mobile app's day format.
     */
    private static String reminderDay(LocalDate visitDay, Clock clock) {
        if (clock != null) {
            LocalDate today = LocalDate.now(clock.withZone(TimeZones.KYIV));
            if (visitDay.equals(today)) {
                return "сьогодні";
            }
            if (visitDay.equals(today.plusDays(1))) {
                return "завтра";
            }
        }
        return shortDate(visitDay);
    }

    /** «пт, 3 жовтня, 14:30» in Europe/Kyiv — never the server or device zone. */
    static String whenLabel(Instant startsAt) {
        ZonedDateTime kyiv = startsAt.atZone(TimeZones.KYIV);
        return "%s, %02d:%02d".formatted(shortDate(kyiv.toLocalDate()), kyiv.getHour(), kyiv.getMinute());
    }

    /** «пт, 3 жовтня» — weekday abbreviation, day, genitive month. */
    private static String shortDate(LocalDate day) {
        return "%s, %d %s".formatted(
                WEEKDAYS[day.getDayOfWeek().getValue() - 1],
                day.getDayOfMonth(),
                MONTHS_GENITIVE[day.getMonthValue() - 1]);
    }

    /**
     * NFKC-folds (so full-width {@code ｗｗｗ．evil．com} cannot dodge the URL filter), turns every
     * Unicode whitespace into one space, strips control/format characters, removes URL-like tokens,
     * collapses whitespace and caps length; null when nothing visible is left.
     */
    private static String sanitize(String raw) {
        if (raw == null) {
            return null;
        }
        String bounded = raw.codePointCount(0, raw.length()) <= MAX_RAW_LENGTH
                ? raw
                : raw.substring(0, raw.offsetByCodePoints(0, MAX_RAW_LENGTH));
        String folded = Normalizer.normalize(bounded, Normalizer.Form.NFKC);
        String spaced = WHITESPACE.matcher(folded).replaceAll(" ");
        String visible = INVISIBLE.matcher(spaced).replaceAll("");
        String noUrls = URL_LIKE.matcher(visible).replaceAll("");
        String clean = WHITESPACE.matcher(noUrls).replaceAll(" ").trim();
        if (clean.isEmpty()) {
            return null;
        }
        if (clean.codePointCount(0, clean.length()) <= MAX_NAME_LENGTH) {
            return clean;
        }
        return clean.substring(0, clean.offsetByCodePoints(0, MAX_NAME_LENGTH)) + "…";
    }
}
