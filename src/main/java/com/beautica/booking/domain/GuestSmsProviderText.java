package com.beautica.booking.domain;

import com.beautica.common.util.Placeholders;

import java.text.Normalizer;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase 435 audit-fix — the ONE place provider-written text is made safe for a Beautica-branded guest SMS (the 24h /
 * 2h reminders) and the guest's own page (location note). A walk-in phone was typed by the provider and never opted
 * in, so the salon name (up to 255 chars of any text) and the street / legacy address must not turn the SMS into the
 * provider's own advert or phishing carrier.
 *
 * <ul>
 *   <li>every value is flattened to one line ({@link Placeholders#singleLine});</li>
 *   <li>the salon name and the address are DROPPED when they look like a URL or a domain (a scheme, {@code www.},
 *       {@code label.tld}, an IPv4);</li>
 *   <li>the master name is DROPPED on the same rule (audit-fix cycle 2): registration forbids digits and control
 *       characters but not dots, so {@code t.me/promo} or {@code bit.ly/sale} is a legal first/last name;</li>
 *   <li>URL detection runs on an NFKC-normalised copy with every {@code \p{Cf}} format character (zero-width,
 *       soft hyphen, bidi overrides) removed («№» mapped to «#» first, so NFKC's «No» never reads as a TLD); it
 *       accepts look-alike dots, a space before a dot, spaces around a dot only for {@code www}, IPv4,
 *       {@code label . tld/} and look-alike TLDs (never Latin «vul. Khreshchatyk»), and checks a Cyrillic→Latin
 *       look-alike skeleton against common TLDs;</li>
 *   <li>salon name ≤ {@value #MAX_SALON_NAME}, address ≤ {@value #MAX_ADDRESS}, master name
 *       ≤ {@value #MAX_PERSON_NAME} UTF-16 units, truncated with «…» never inside a surrogate pair;</li>
 *   <li>the URL check runs again on the shortened value: a hit cuts back to the previous word, and the value is
 *       dropped only when that text is still URL-like or has no earlier word;</li>
 *   <li>the location note ({@link #locationNote}) follows the address rules (one line,
 *       ≤ {@value #MAX_LOCATION_NOTE}, dropped when URL-like).</li>
 * </ul>
 */
public final class GuestSmsProviderText {

    public static final int MAX_SALON_NAME = 40;
    public static final int MAX_ADDRESS = 60;
    public static final int MAX_PERSON_NAME = 40;
    /** Phase 435 follow-up — the provider's «how to find us» note shown in brackets after the address. */
    public static final int MAX_LOCATION_NOTE = 60;

    private static final String ELLIPSIS = "…";

    /** A dot as typed, or a look-alike (one-dot leader, ideographic, small / full-width / half-width full stop). */
    private static final String DOT_CHAR = "[.\\u2024\\u3002\\uFE52\\uFF0E\\uFF61]";
    private static final String SPACE = "[\\s\\p{Z}]*";
    /** A dot with any whitespace around it ({@code t . me}) — only where a false positive is unlikely. */
    private static final String SPACED_DOT = SPACE + DOT_CHAR + SPACE;
    /**
     * A dot with whitespace allowed BEFORE it only ({@code bit .ly}): Latin prose and addresses put a space AFTER an
     * abbreviation dot («vul. Khreshchatyk», «Nails. Studio»), never a domain.
     */
    private static final String TIGHT_DOT = SPACE + DOT_CHAR;
    private static final String NOT_WORD = "(?![\\p{L}\\p{N}])";
    private static final Pattern URL_LIKE = Pattern.compile(
            "(?iu)"
                    + "[a-z][a-z0-9+.\\-]*://"                                    // any scheme://
                    + "|\\b(?:https?|ftp|mailto|javascript|data|tel|sms|tg|viber|whatsapp|intent):" // scheme:
                    + "|\\bwww" + SPACED_DOT                                       // www.
                    + "|[\\p{L}\\p{N}\\-]" + TIGHT_DOT + "[a-z]{2,24}" + NOT_WORD   // label.tld (ASCII TLD)
                    + "|[\\p{L}\\p{N}\\-]" + SPACED_DOT + "[a-z]{2,24}" + SPACE + "/" // label . tld/path
                    // Cyrillic TLDs. «ком», «орг» and «бг» are left out on purpose: addresses use them as
                    // abbreviations (phase 693 D19).
                    + "|[\\p{L}\\p{N}\\-]" + TIGHT_DOT
                    + "(?:укр|рф|бел|срб|қаз|мон|мкд|ею|онлайн|сайт|католик"
                    + "|\\u0434\\u0435\\u0442\\u0438"               // xn--d1acj3b
                    + "|\\u043C\\u043E\\u0441\\u043A\\u0432\\u0430" // xn--80adxhks
                    + "|\\u0440\\u0443\\u0441)"                     // xn--p1acf
                    + NOT_WORD
                    + "|\\b\\d{1,3}" + SPACED_DOT + "\\d{1,3}" + SPACED_DOT + "\\d{1,3}" + SPACED_DOT
                    + "\\d{1,3}\\b");                                                 // IPv4

    /**
     * Common TLDs a Cyrillic look-alike can spell ({@code t.mе}, {@code bit.lу}, {@code promo.соm}). Matched on the
     * Latin skeleton; a hit counts only when the matched span holds a non-ASCII letter, so plain Latin text («Beauty.
     * Pro») is left to {@link #URL_LIKE}.
     */
    private static final Pattern LOOKALIKE_TLD = Pattern.compile(
            "(?u)[\\p{L}\\p{N}\\-]" + SPACED_DOT
                    + "(?:com|net|org|me|io|co|ly|cc|info|biz|shop|site|online|store|link|xyz|app|pro|top|club|page|bio)"
                    + NOT_WORD);

    /** «№» — NFKC turns it into «No», which reads as a TLD («буд. № 5»); replaced before NFKC, detection only. */
    private static final char NUMERO_SIGN = '\u2116';

    /** Lower-case Cyrillic letters that render like a Latin one (input already lower-cased). */
    private static final String CYRILLIC_LOOKALIKES = "авекмнорстухіјѕһԁӏ";
    private static final String LATIN_SKELETON = "abekmhopctyxijshdl";

    private static final Pattern FORMAT_CHARS = Pattern.compile("\\p{Cf}");

    private GuestSmsProviderText() {
    }

    /** The salon name for an SMS, or empty when absent or URL-like (leave it out). */
    public static Optional<String> salonName(String raw) {
        return droppingUrls(raw, MAX_SALON_NAME);
    }

    /** The address for an SMS, or empty when absent or URL-like (drop the address line). */
    public static Optional<String> address(String raw) {
        return droppingUrls(raw, MAX_ADDRESS);
    }

    /**
     * Phase 435 follow-up — the location note («landmark / how to find») for an SMS, or empty when absent or URL-like
     * (leave it out). Same rules as the address: one line, ≤ {@value #MAX_LOCATION_NOTE}.
     */
    public static Optional<String> locationNote(String raw) {
        return droppingUrls(raw, MAX_LOCATION_NOTE);
    }

    /**
     * The master name for an SMS (one line, capped), or empty when absent or URL-like — the caller then leaves it out.
     */
    public static Optional<String> masterName(String raw) {
        return droppingUrls(raw, MAX_PERSON_NAME);
    }

    /**
     * {@code true} when {@code value} holds a scheme, {@code www.}, a {@code label.tld} or an IPv4 — checked after
     * NFKC normalisation with {@code \p{Cf}} removed, and on a Cyrillic look-alike skeleton against common TLDs.
     */
    public static boolean looksLikeUrl(String value) {
        if (value == null) {
            return false;
        }
        String normalised = normalise(value);
        return URL_LIKE.matcher(normalised).find() || hasLookalikeTld(normalised);
    }

    private static boolean hasLookalikeTld(String normalised) {
        // Character.toLowerCase keeps one char per char, so skeleton indices line up with normalised.
        Matcher matcher = LOOKALIKE_TLD.matcher(latinSkeleton(normalised));
        while (matcher.find()) {
            if (normalised.substring(matcher.start(), matcher.end()).chars().anyMatch(c -> c > 0x7F)) {
                return true;
            }
        }
        return false;
    }

    private static String normalise(String value) {
        String stripped = FORMAT_CHARS.matcher(value.replace(NUMERO_SIGN, '#')).replaceAll("");
        return FORMAT_CHARS.matcher(Normalizer.normalize(stripped, Normalizer.Form.NFKC)).replaceAll("");
    }

    private static String latinSkeleton(String value) {
        StringBuilder skeleton = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = Character.toLowerCase(value.charAt(i));
            int at = CYRILLIC_LOOKALIKES.indexOf(c);
            skeleton.append(at < 0 ? c : LATIN_SKELETON.charAt(at));
        }
        return skeleton.toString();
    }

    /**
     * {@code value} cut to at most {@code max} UTF-16 units including the trailing «…»; never splits a surrogate
     * pair, trailing whitespace before the «…» is trimmed. A value that fits is returned unchanged.
     */
    public static String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        int end = max - ELLIPSIS.length();
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end).stripTrailing() + ELLIPSIS;
    }

    private static Optional<String> droppingUrls(String raw, int max) {
        String flat = Placeholders.singleLine(raw);
        if (flat.isEmpty() || looksLikeUrl(flat)) {
            return Optional.empty();
        }
        String cut = truncate(flat, max);
        if (!looksLikeUrl(cut)) {
            return Optional.of(cut);
        }
        // Truncation can itself form a URL («вул. Со…» reads as «.co»): cut back to the previous word.
        int space = cut.lastIndexOf(' ');
        if (space < 0) {
            return Optional.empty();
        }
        String shorter = cut.substring(0, space).stripTrailing() + ELLIPSIS;
        return looksLikeUrl(shorter) ? Optional.empty() : Optional.of(shorter);
    }
}
