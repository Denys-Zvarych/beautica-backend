package com.beautica.master.dto;

import com.beautica.master.entity.WeekdayMode;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Extra-hours request DTOs — Bean Validation (B561, anti-bug §A)")
class ExtraHoursDtoValidationTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    private static WorkIntervalDto iv(int fromH, int toH) {
        return new WorkIntervalDto(LocalTime.of(fromH, 0), LocalTime.of(toH, 0));
    }

    @Test
    @DisplayName("should accept when interval mode carries only intervals")
    void should_accept_when_intervalModeCarriesOnlyIntervals() {
        assertThat(validator.validate(new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(iv(10, 11)), null))).isEmpty();
        assertThat(validator.validate(new ExtraHoursRequest(WeekdayMode.INTERVAL, List.of(iv(10, 11)), null, false)))
                .isEmpty();
    }

    @Test
    @DisplayName("should accept when explicit mode carries only times")
    void should_accept_when_explicitModeCarriesOnlyTimes() {
        assertThat(validator.validate(
                new AddExtraHoursRequest(WeekdayMode.EXPLICIT_TIMES, null, List.of(LocalTime.of(10, 0))))).isEmpty();
    }

    @Test
    @DisplayName("should reject when mode is missing")
    void should_reject_when_modeIsMissing() {
        assertThat(validator.validate(new AddExtraHoursRequest(null, List.of(iv(10, 11)), null))).isNotEmpty();
        assertThat(validator.validate(new ExtraHoursRequest(null, List.of(iv(10, 11)), null, false))).isNotEmpty();
    }

    @Test
    @DisplayName("should reject when both lists are sent or neither")
    void should_reject_when_bothListsAreSentOrNeither() {
        assertThat(validator.validate(new AddExtraHoursRequest(
                WeekdayMode.INTERVAL, List.of(iv(10, 11)), List.of(LocalTime.of(12, 0))))).isNotEmpty();
        assertThat(validator.validate(new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(), null))).isNotEmpty();
        assertThat(validator.validate(new ExtraHoursRequest(WeekdayMode.EXPLICIT_TIMES, null, List.of(), false)))
                .isNotEmpty();
    }

    @Test
    @DisplayName("should reject when mode disagrees with the list sent")
    void should_reject_when_modeDisagreesWithTheListSent() {
        assertThat(validator.validate(new AddExtraHoursRequest(
                WeekdayMode.EXPLICIT_TIMES, List.of(iv(10, 11)), null))).isNotEmpty();
    }

    @Test
    @DisplayName("should reject when lists exceed their caps or hold nulls")
    void should_reject_when_listsExceedTheirCapsOrHoldNulls() {
        List<WorkIntervalDto> seven = IntStream.range(0, 7).mapToObj(i -> iv(i * 2, i * 2 + 1)).toList();
        List<LocalTime> twentyFive = IntStream.range(0, 25).mapToObj(i -> LocalTime.of(i % 24, 0)).toList();
        List<WorkIntervalDto> nullInterval = new ArrayList<>();
        nullInterval.add(null);

        assertThat(validator.validate(new AddExtraHoursRequest(WeekdayMode.INTERVAL, seven, null))).isNotEmpty();
        assertThat(validator.validate(new AddExtraHoursRequest(WeekdayMode.EXPLICIT_TIMES, null, twentyFive)))
                .isNotEmpty();
        assertThat(validator.validate(new AddExtraHoursRequest(WeekdayMode.INTERVAL, nullInterval, null))).isNotEmpty();
    }

    @Test
    @DisplayName("should reject when a window ends before it starts")
    void should_reject_when_aWindowEndsBeforeItStarts() {
        assertThat(validator.validate(new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(iv(12, 10)), null)))
                .isNotEmpty();
    }

    @Test
    @DisplayName("should require date and allow an empty set when validating the conflict query")
    void should_requireDateAndAllowAnEmptySet_when_validatingTheConflictQuery() {
        assertThat(validator.validate(new ExtraHoursConflictQueryRequest(LocalDate.of(2027, 3, 10), null, null, null)))
                .as("an empty set means remove").isEmpty();
        assertThat(validator.validate(new ExtraHoursConflictQueryRequest(null, null, null, null))).isNotEmpty();
        assertThat(validator.validate(new ExtraHoursConflictQueryRequest(
                LocalDate.of(2027, 3, 10), WeekdayMode.INTERVAL, List.of(iv(10, 11)), List.of(LocalTime.of(12, 0)))))
                .isNotEmpty();
    }
}
