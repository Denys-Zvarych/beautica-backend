package com.beautica.master.dto;

import com.beautica.master.entity.ScheduleExceptionKind;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("OverrideConflictQueryRequest — replaceExtraHours validation (B587)")
class OverrideReplaceExtraHoursValidationTest {

    private static final LocalDate FROM = LocalDate.of(2026, 9, 1);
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

    private static OverrideConflictQueryRequest request(LocalDate to, boolean replace) {
        return new OverrideConflictQueryRequest(FROM, to, ScheduleExceptionKind.CUSTOM_HOURS, WeekdayMode.INTERVAL,
                List.of(new WorkIntervalDto(LocalTime.of(9, 0), LocalTime.of(12, 0))), null, replace);
    }

    @Test
    @DisplayName("should reject a range when replaceExtraHours is true")
    void should_rejectRange_when_replaceExtraHoursTrue() {
        var violations = validator.validate(request(FROM.plusDays(1), true));

        assertThat(violations).anyMatch(v -> v.getPropertyPath().toString().equals("replaceExtraHoursSingleDate"));
    }

    @Test
    @DisplayName("should accept a single date when replaceExtraHours is true")
    void should_acceptSingleDate_when_replaceExtraHoursTrue() {
        assertThat(validator.validate(request(FROM, true))).isEmpty();
    }

    @Test
    @DisplayName("should accept a range when replaceExtraHours is false")
    void should_acceptRange_when_replaceExtraHoursFalse() {
        assertThat(validator.validate(request(FROM.plusDays(3), false))).isEmpty();
    }
}
