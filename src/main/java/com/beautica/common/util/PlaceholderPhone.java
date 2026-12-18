package com.beautica.common.util;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Detects placeholder (fake) guest phones that staff type into a walk-in to satisfy the required field (CLI-135).
 * Such a number is accepted but never SMS'd and never attached to an account.
 *
 * <p>Input is the normalized E.164 form {@code +380} + 2 operator digits + a 7-digit local part. The local part is
 * flagged when all 7 digits are equal or it is one of {@link #SEQUENTIAL_LOCALS}. {@link #sqlPredicate(String)}
 * must flag exactly what {@link #isPlaceholder(String)} flags (NULL and non-matching shapes give false, never NULL).
 */
public final class PlaceholderPhone {

    private static final Pattern SHAPE = Pattern.compile("^\\+380[0-9]{2}([0-9]{7})$");
    private static final Pattern REPEATED = Pattern.compile("^([0-9])\\1{6}$");
    private static final Set<String> SEQUENTIAL_LOCALS = Set.of(
            "0123456", "1234567", "2345678", "3456789", "6543210", "7654321", "8765432", "9876543");
    private static final String SEQUENTIAL_SQL_LIST = "'0123456','1234567','2345678','3456789',"
            + "'6543210','7654321','8765432','9876543'";
    private static final String SQL_HEAD = "COALESCE((";
    private static final String SQL_SHAPE = " ~ '^\\+380[0-9]{9}$' AND (";
    private static final String SQL_MID = " ~ '^\\+380[0-9]{2}([0-9])\\1{6}$' OR substr(";
    private static final String SQL_TAIL = ", 7) IN (" + SEQUENTIAL_SQL_LIST + "))), false)";

    /**
     * {@link #sqlPredicate(String)} for {@code b.guest_phone}, a compile-time constant so it can sit inside a
     * {@code @Query} text block (annotation values must be constants).
     */
    public static final String SQL_B_GUEST_PHONE =
            SQL_HEAD + "b.guest_phone" + SQL_SHAPE + "b.guest_phone" + SQL_MID + "b.guest_phone" + SQL_TAIL;

    private PlaceholderPhone() {
    }

    public static boolean isPlaceholder(String e164) {
        if (e164 == null) {
            return false;
        }
        var m = SHAPE.matcher(e164);
        if (!m.matches()) {
            return false;
        }
        String local = m.group(1);
        return REPEATED.matcher(local).matches() || SEQUENTIAL_LOCALS.contains(local);
    }

    /**
     * SQL boolean expression, true for a placeholder phone in the given column. {@code column} is a trusted
     * identifier (a constant in the calling query), never user input.
     */
    static String sqlPredicate(String column) {
        return SQL_HEAD + column + SQL_SHAPE + column + SQL_MID + column + SQL_TAIL;
    }
}
