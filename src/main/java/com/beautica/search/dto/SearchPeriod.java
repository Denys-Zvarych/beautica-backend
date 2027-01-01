package com.beautica.search.dto;

import com.beautica.common.DateRange;

import java.time.LocalDate;
import java.util.Objects;

/**
 * The days a dated search asks about (phase 757, SRCH-39/40): Kyiv calendar days, both inclusive, already
 * validated and clamped to start no earlier than today by {@code SearchPeriodResolver}. Cache keys hold this
 * value, never the raw parameters.
 */
public record SearchPeriod(LocalDate from, LocalDate to) {

    public SearchPeriod {
        Objects.requireNonNull(from, "from must not be null");
        Objects.requireNonNull(to, "to must not be null");
    }

    /** The same days as the range the free-time verdict takes. */
    public DateRange toDateRange() {
        return new DateRange(from, to);
    }
}
