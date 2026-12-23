package com.beautica.auth.social;

import java.util.regex.Pattern;

/**
 * B672 (D12) — the name pre-filled on the sign-up name step: {@code given_name} + {@code family_name}, else
 * {@code name}, cleaned to the AUTH name rules (no control characters, no digits, at most 100 characters). The user
 * edits it; empty is fine.
 */
final class SuggestedName {

    private static final int MAX_LENGTH = 100;
    private static final Pattern FORBIDDEN = Pattern.compile("[\\p{Cntrl}\\p{Nd}]");
    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+");

    private SuggestedName() {
    }

    static String of(SocialProfile profile) {
        String joined = join(profile.givenName(), profile.familyName());
        String raw = joined.isEmpty() ? nullToEmpty(profile.fullName()) : joined;
        String cleaned = WHITESPACE_RUN.matcher(FORBIDDEN.matcher(raw).replaceAll(" ")).replaceAll(" ").strip();
        return clamp(cleaned);
    }

    /** At most 100 code points (the {@code VARCHAR(100)} name columns), never splitting a surrogate pair; null stays null. */
    static String clamp(String name) {
        return name == null || name.codePointCount(0, name.length()) <= MAX_LENGTH
                ? name
                : name.substring(0, name.offsetByCodePoints(0, MAX_LENGTH)).strip();
    }

    private static String join(String given, String family) {
        return (nullToEmpty(given).strip() + " " + nullToEmpty(family).strip()).strip();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
