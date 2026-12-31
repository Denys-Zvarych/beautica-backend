package com.beautica.notification.telegram;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase 772 — Telegram turns {@code @handle}, {@code /command}, {@code #tag}, {@code $CASH} and bare domains in a plain
 * message into tappable entities, and provider, salon and service names are written by users. An invisible word joiner
 * after every {@code @}, {@code #} and {@code $}, after a dot with a letter (or a mark or invisible character) behind
 * it, and after a slash that starts a command breaks the entity and leaves the text reading the same. A slash inside a
 * word («Манікюр/педикюр», «24/7») and a dot before a digit (dates, times) stay as they are. A link with an
 * {@code http(s)://} scheme is skipped as a whole, so our own links stay whole; the name filters already drop anything
 * with a scheme. Phone and card numbers are not touched. For the Telegram text only, never for SMS.
 */
public final class TelegramEntityGuard {

    private static final Pattern LINK_OR_SYMBOL = Pattern.compile(
            "https?://\\S+"
                    + "|[@#$]"
                    + "|\\.(?=[\\p{L}\\p{M}\\p{Cf}])"
                    + "|(?<![\\p{L}\\p{N}])/(?=[A-Za-z0-9_])");

    private static final String WORD_JOINER = "\u2060";

    private TelegramEntityGuard() {
    }

    public static String defuse(String text) {
        return LINK_OR_SYMBOL.matcher(text).replaceAll(m -> Matcher.quoteReplacement(
                m.group().length() == 1 ? m.group() + WORD_JOINER : m.group()));
    }
}
