package com.beautica.search.service;

import com.beautica.common.TimeZones;
import com.beautica.common.exception.FieldValidationException;
import com.beautica.config.BookingSmsProperties;
import com.beautica.search.dto.SearchPeriod;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("SearchPeriodResolver — the date rules of search (SRCH-40)")
class SearchPeriodResolverTest {

    private static final LocalDate TODAY = LocalDate.of(2027, 3, 1);

    private final SearchPeriodResolver resolver = resolverAt(TODAY.atTime(10, 0));

    private static SearchPeriodResolver resolverAt(LocalDateTime kyivTime) {
        Instant instant = kyivTime.atZone(TimeZones.KYIV).toInstant();
        return new SearchPeriodResolver(Clock.fixed(instant, ZoneOffset.UTC), new BookingSmsProperties());
    }

    private static void assertRejected(SearchPeriodResolver resolver, String from, String to, String field) {
        assertThatThrownBy(() -> resolver.resolve(from, to))
                .isInstanceOfSatisfying(FieldValidationException.class,
                        ex -> assertThat(ex.getErrors()).containsOnlyKeys(field));
    }

    @Test
    void should_returnEmpty_when_neitherParameterIsSent() {
        assertThat(resolver.resolve(null, null)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "1/2/27", "01/02/2027", "2027-03-02Z", "2027-03-02+02:00", "2027-03-02T10:00",
            "+999999999-01-01", "2027-02-30", " 2027-03-02", "2027-03-02,2027-03-02"})
    void should_rejectThatField_when_formatIsNotAnIsoDay(String raw) {
        assertRejected(resolver, raw, "2027-03-02", "dateFrom");
        assertRejected(resolver, "2027-03-02", raw, "dateTo");
    }

    @Test
    void should_rejectTheMissingField_when_onlyOneIsSent() {
        assertRejected(resolver, "2027-03-02", null, "dateTo");
        assertRejected(resolver, null, "2027-03-02", "dateFrom");
    }

    @Test
    void should_answerWithTheFirstFailingRow_when_formatAndPresenceBothFail() {
        assertRejected(resolver, "bad", null, "dateFrom");
        assertRejected(resolver, null, "bad", "dateTo");
    }

    @ParameterizedTest
    @CsvSource({
            "2027-03-05, 2027-03-04",   // order
            "2027-03-01, 2027-04-01",   // 32 days
            "2027-02-27, 2027-03-30",   // 32 days as sent, 30 after clamping
            "2027-02-28, 2027-02-28",   // yesterday
            "2027-01-01, 2027-01-31",   // wholly past
            "2029-03-01, 2029-03-01",   // today + 731
    })
    void should_rejectDateTo_when_rangeRuleFails(String from, String to) {
        assertRejected(resolver, from, to, "dateTo");
    }

    @ParameterizedTest
    @CsvSource({
            "2027-03-01, 2027-03-01, 2027-03-01, 2027-03-01",   // today
            "2027-03-01, 2027-03-31, 2027-03-01, 2027-03-31",   // 31 days
            "2029-02-28, 2029-02-28, 2029-02-28, 2029-02-28",   // today + 730
            "2027-02-20, 2027-03-01, 2027-03-01, 2027-03-01",   // began earlier: counted from today
            "2027-03-28, 2027-03-28, 2027-03-28, 2027-03-28",   // spring clock change
            "2027-10-31, 2027-10-31, 2027-10-31, 2027-10-31",   // autumn clock change
            "2027-10-01, 2027-10-31, 2027-10-01, 2027-10-31",
    })
    void should_returnClampedPeriod_when_valid(LocalDate from, LocalDate to, LocalDate expectedFrom,
                                               LocalDate expectedTo) {
        assertThat(resolver.resolve(from.toString(), to.toString()))
                .contains(new SearchPeriod(expectedFrom, expectedTo));
    }

    @Test
    void should_useTheKyivDay_when_utcIsStillOnThePreviousOne() {
        SearchPeriodResolver justAfterMidnight = resolverAt(LocalDateTime.of(2027, 1, 10, 0, 0, 1));
        SearchPeriodResolver justBeforeMidnight = resolverAt(LocalDateTime.of(2027, 1, 9, 23, 59, 59));

        assertRejected(justAfterMidnight, "2027-01-09", "2027-01-09", "dateTo");
        assertThat(justBeforeMidnight.resolve("2027-01-09", "2027-01-09")).isPresent();
    }
}
