package com.beautica.search.service;

import com.beautica.booking.service.SlotCalculationService;
import com.beautica.common.TimeZones;
import com.beautica.common.exception.FieldValidationException;
import com.beautica.config.BookingSmsProperties;
import com.beautica.search.dto.SearchPeriod;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The one place for the date rules of search (phase 757 D4, SRCH-40). Checks run in the order of the phase
 * contract and the first failure answers, with a fixed text: what the caller sent is never repeated. A
 * parameter sent twice arrives joined by a comma and therefore fails the format rule.
 */
@Component
public class SearchPeriodResolver {

    static final String DATE_FROM = "dateFrom";
    static final String DATE_TO = "dateTo";

    static final String MSG_FORMAT = "Date must be written as yyyy-MM-dd";
    static final String MSG_MISSING = "Both dateFrom and dateTo are required";
    static final String MSG_ORDER = "dateTo must not be before dateFrom";
    static final String MSG_LENGTH =
            "Period must be at most " + SlotCalculationService.MAX_PERIOD_DAYS + " days";
    static final String MSG_HORIZON = "Period ends too far in the future";
    static final String MSG_PAST = "Period is in the past";

    /** ASCII digits only; {@link LocalDate#parse} alone would also accept signed, longer years. */
    private static final Pattern DAY = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    private final Clock kyivClock;
    private final BookingSmsProperties bookingProperties;

    public SearchPeriodResolver(Clock clock, BookingSmsProperties bookingProperties) {
        this.kyivClock = clock.withZone(TimeZones.KYIV);
        this.bookingProperties = bookingProperties;
    }

    /**
     * @return empty when neither parameter is sent; otherwise the period, counted from today when it began earlier
     * @throws FieldValidationException 400 naming the field that broke a rule
     */
    public Optional<SearchPeriod> resolve(String dateFrom, String dateTo) {
        if (dateFrom == null && dateTo == null) {
            return Optional.empty();
        }
        LocalDate from = parse(DATE_FROM, dateFrom);
        LocalDate to = parse(DATE_TO, dateTo);
        if (from == null) {
            throw invalid(DATE_FROM, MSG_MISSING);
        }
        if (to == null) {
            throw invalid(DATE_TO, MSG_MISSING);
        }
        LocalDate today = LocalDate.now(kyivClock);
        checkRange(from, to, today);
        return Optional.of(new SearchPeriod(from.isBefore(today) ? today : from, to));
    }

    private void checkRange(LocalDate from, LocalDate to, LocalDate today) {
        if (to.isBefore(from)) {
            throw invalid(DATE_TO, MSG_ORDER);
        }
        // As sent, before clamping.
        if (ChronoUnit.DAYS.between(from, to) >= SlotCalculationService.MAX_PERIOD_DAYS) {
            throw invalid(DATE_TO, MSG_LENGTH);
        }
        if (to.isAfter(today.plusDays(bookingProperties.getMaxDaysAhead()))) {
            throw invalid(DATE_TO, MSG_HORIZON);
        }
        if (to.isBefore(today)) {
            throw invalid(DATE_TO, MSG_PAST);
        }
    }

    /** {@code null} stays {@code null}: an absent parameter is judged after both formats. */
    private static LocalDate parse(String field, String raw) {
        if (raw == null) {
            return null;
        }
        if (!DAY.matcher(raw).matches()) {
            throw invalid(field, MSG_FORMAT);
        }
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException ex) {
            throw invalid(field, MSG_FORMAT);
        }
    }

    private static FieldValidationException invalid(String field, String message) {
        return new FieldValidationException(Map.of(field, message));
    }
}
