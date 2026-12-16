package com.beautica.notification.service;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("OutboxBacklogMonitorProperties — bounds (phase 668)")
class OutboxBacklogMonitorPropertiesTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void init() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void close() {
        factory.close();
    }

    private static int violations(long intervalMs, long initialDelayMs, int stuck, int stale) {
        return validator.validate(new OutboxBacklogMonitorProperties(true, intervalMs, initialDelayMs, stuck, stale)).size();
    }

    @Test
    @DisplayName("defaults (60000 / 120000 / 15 / 5) are valid")
    void should_accept_when_defaults() {
        assertThat(violations(60_000, 120_000, 15, 5)).isZero();
    }

    @Test
    @DisplayName("interval-ms: 10000 accepted, 9999 rejected")
    void should_enforceIntervalLowerBound() {
        assertThat(violations(10_000, 0, 15, 5)).isZero();
        assertThat(violations(9_999, 0, 15, 5)).isEqualTo(1);
    }

    @Test
    @DisplayName("initial-delay-ms: 0 accepted, -1 rejected")
    void should_enforceInitialDelayLowerBound() {
        assertThat(violations(60_000, 0, 15, 5)).isZero();
        assertThat(violations(60_000, -1, 15, 5)).isEqualTo(1);
    }

    @Test
    @DisplayName("stuck-after-minutes: 1 accepted, 0 rejected")
    void should_enforceStuckLowerBound() {
        assertThat(violations(60_000, 0, 1, 5)).isZero();
        assertThat(violations(60_000, 0, 0, 5)).isEqualTo(1);
    }

    @Test
    @DisplayName("stale-after-minutes: 2 accepted, 1 rejected")
    void should_enforceStaleLowerBound() {
        assertThat(violations(60_000, 0, 15, 2)).isZero();
        assertThat(violations(60_000, 0, 15, 1)).isPositive();
    }

    @Test
    @DisplayName("stale-after must exceed interval: 2 min stale vs 120000 ms interval rejected, vs 119999 accepted")
    void should_rejectStaleNotExceedingInterval() {
        assertThat(violations(120_000, 0, 15, 2)).isEqualTo(1);
        assertThat(violations(119_999, 0, 15, 2)).isZero();
    }
}
