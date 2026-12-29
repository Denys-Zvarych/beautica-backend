package com.beautica.search.dto;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Scale normalisation for the search requests' decimals, which runs before Bean Validation. */
final class SearchNumbers {

    private static final int SCALE = 2;

    /** Above every bound of the search requests (8 integer digits at most). */
    private static final int MAX_INTEGER_DIGITS = 10;

    /** Well above a float artifact such as {@code 1700.0000000000002}. */
    private static final int MAX_FRACTION_DIGITS = 40;

    private SearchNumbers() {
    }

    /**
     * Rounds to scale 2 ({@code HALF_UP}). A value whose magnitude or scale is absurd is returned as it is, so
     * validation rejects it: {@code setScale} on {@code 1e50000000} would build fifty million digits first. Zero is
     * zero in every notation ({@code 0e50000000} included).
     */
    static BigDecimal toPriceScale(BigDecimal value) {
        if (value == null) {
            return null;
        }
        if (value.signum() == 0) {
            return BigDecimal.ZERO.setScale(SCALE);
        }
        // long: precision - scale overflows int for 1e2147483647
        if ((long) value.precision() - value.scale() > MAX_INTEGER_DIGITS || value.scale() > MAX_FRACTION_DIGITS) {
            return value;
        }
        return value.setScale(SCALE, RoundingMode.HALF_UP);
    }
}
