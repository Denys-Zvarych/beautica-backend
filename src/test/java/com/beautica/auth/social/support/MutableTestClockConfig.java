package com.beautica.auth.social.support;

import com.beautica.support.MutableTestClock;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Instant;

/**
 * B671 shared fixture — {@code @Import} to replace the application {@link java.time.Clock} with a
 * {@link MutableTestClock} the test can move (ticket expiry boundaries, replay-guard expiry). Inject the clock as
 * {@code MutableTestClock} to advance it; reset it in {@code @BeforeEach}.
 */
@TestConfiguration
public class MutableTestClockConfig {

    public static final Instant START = Instant.parse("2026-12-19T12:00:00Z");

    @Bean
    @Primary
    public MutableTestClock mutableTestClock() {
        return new MutableTestClock(START);
    }
}
