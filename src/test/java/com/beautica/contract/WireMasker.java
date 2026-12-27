package com.beautica.contract;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 702 (D2) — replaces the few per-run values in a raw response body. Every value is CHECKED before it is
 * replaced; nothing else is touched, so field order, null handling and number/date formats stay real wire text.
 */
final class WireMasker {

    /** Spring Boot's error body {@code timestamp}: {@code java.util.Date} as Jackson writes it. */
    static final Pattern ERROR_TIMESTAMP = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\+00:00");

    private static final Set<String> ACCESS_CLAIMS = Set.of("sub", "jti", "email", "role", "type", "iat", "exp");
    private static final Pattern REFRESH_ALPHABET = Pattern.compile("[A-Za-z0-9._-]{100,512}");
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private WireMasker() {
    }

    /** @param clockFields JSON field name to the exact pattern its value must have; written as {@code <instant>}. */
    static String mask(String body, Map<String, Pattern> clockFields) {
        String masked = replaceField(body, "accessToken", "<jwt>", WireMasker::checkAccessToken);
        masked = replaceField(masked, "guestToken", "<jwt>", WireMasker::checkAccessToken);
        masked = replaceField(masked, "refreshToken", "<refresh>",
                value -> assertThat(value).as("refresh token shape").matches(REFRESH_ALPHABET));
        masked = replaceField(masked, "requestId", "<request-id>",
                value -> assertThat(value).as("generated requestId").matches(UUID_TEXT));
        for (Map.Entry<String, Pattern> field : clockFields.entrySet()) {
            masked = replaceField(masked, field.getKey(), "<instant>",
                    value -> assertThat(value).as("clock moment %s", field.getKey()).matches(field.getValue()));
        }
        return numberUuids(masked);
    }

    private interface Check {
        void verify(String value);
    }

    /** Only string values are matched: a null or a number stays as it was written. */
    private static String replaceField(String body, String field, String placeholder, Check check) {
        Matcher matcher = Pattern.compile("(\"" + Pattern.quote(field) + "\":\")([^\"]*)(\")").matcher(body);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            check.verify(matcher.group(2));
            matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(1) + placeholder + matcher.group(3)));
        }
        return matcher.appendTail(out).toString();
    }

    private static void checkAccessToken(String token) {
        String[] parts = token.split("\\.", -1);
        assertThat(parts).as("access token parts").hasSize(3).doesNotContain("");
        assertThat(decode(parts[0])).as("access token header").contains("\"alg\":\"HS256\"");
        Set<String> claims = new java.util.HashSet<>();
        Matcher names = Pattern.compile("\"(\\w+)\":").matcher(decode(parts[1]));
        while (names.find()) {
            claims.add(names.group(1));
        }
        assertThat(claims).as("access token claim names").isEqualTo(ACCESS_CLAIMS);
    }

    private static String decode(String part) {
        return new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8);
    }

    private static String numberUuids(String body) {
        Map<String, Integer> numbers = new LinkedHashMap<>();
        Matcher matcher = UUID_TEXT.matcher(body);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value = matcher.group();
            assertThat(UUID.fromString(value)).hasToString(value);
            int number = numbers.computeIfAbsent(value, key -> numbers.size() + 1);
            matcher.appendReplacement(out, "<uuid-" + number + ">");
        }
        return matcher.appendTail(out).toString();
    }
}
