package com.beautica.user.security;

import com.beautica.auth.LoginFailureLimiter;
import com.beautica.user.security.StepUpAttemptGate.Claim;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("StepUpAttemptGate — the account-wide step-up guess count (B689 D16)")
class StepUpAttemptGateTest {

    private static final int CAP = LoginFailureLimiter.MAX_FAILURES;
    private static final UUID USER = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-23T10:00:00Z"));
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };
    private final StepUpAttemptGate gate = new StepUpAttemptGate(clock);

    private void advance(Duration by) {
        now.set(now.get().plus(by));
    }

    private Claim claimFresh() {
        return gate.claim(USER, now.get());
    }

    private void fail(int times) {
        for (int i = 0; i < times; i++) {
            assertThat(claimFresh()).isEqualTo(Claim.ADMITTED);
            gate.settle(USER, false);
        }
    }

    @Test
    @DisplayName("the 11th claim is refused while ten are in flight")
    void should_refuseEleventhClaim_when_tenInFlight() {
        for (int i = 0; i < CAP; i++) {
            assertThat(claimFresh()).isEqualTo(Claim.ADMITTED);
        }

        assertThat(claimFresh()).isEqualTo(Claim.REFUSED);
        assertThat(gate.isCapped(USER)).isFalse();
    }

    @Test
    @DisplayName("the 10th settled failure reports the cap")
    void should_reportCapOnce_when_tenthFailureSettles() {
        fail(CAP - 1);
        claimFresh();

        boolean atCap = gate.settle(USER, false);

        assertThat(atCap).isTrue();
        assertThat(gate.isCapped(USER)).isTrue();
    }

    @Test
    @DisplayName("a claim and a match neither reset the count nor restart the window")
    void should_neitherResetNorRestartWindow_when_claimedAndMatched() {
        fail(CAP - 1);
        advance(Duration.ofMinutes(10));
        claimFresh();
        assertThat(gate.settle(USER, true)).isFalse();
        claimFresh();
        assertThat(gate.settle(USER, true)).isFalse();

        advance(Duration.ofMinutes(5));

        assertThat(claimFresh()).isEqualTo(Claim.ADMITTED);
        assertThat(gate.settle(USER, false)).as("the 9 old failures expired with their window").isFalse();
    }

    @Test
    @DisplayName("a match inside the window keeps the count")
    void should_keepCount_when_matchedInsideTheWindow() {
        fail(CAP - 1);
        claimFresh();
        gate.settle(USER, true);
        claimFresh();

        assertThat(gate.settle(USER, false)).isTrue();
    }

    @Test
    @DisplayName("a token older than the cap is answered session ended")
    void should_answerSessionEnded_when_tokenOlderThanCap() {
        Instant oldToken = now.get();
        advance(Duration.ofSeconds(1));
        fail(CAP);

        assertThat(gate.claim(USER, oldToken)).isEqualTo(Claim.SESSION_ENDED);
    }

    @Test
    @DisplayName("at the cap a fresh session is admitted one at a time")
    void should_admitOneAtATime_when_freshSessionAtCap() {
        fail(CAP);
        advance(Duration.ofSeconds(1));

        assertThat(claimFresh()).isEqualTo(Claim.ADMITTED);
        assertThat(claimFresh()).isEqualTo(Claim.REFUSED);
        gate.settle(USER, true);
        assertThat(claimFresh()).isEqualTo(Claim.ADMITTED);
    }

    @Test
    @DisplayName("a failure at the cap restarts the window and moves the cap")
    void should_restartWindowAndMoveCap_when_failureAtCap() {
        fail(CAP);
        advance(Duration.ofMinutes(10));
        Instant betweenTheTwoCaps = now.get();
        advance(Duration.ofSeconds(1));
        fail(1);
        advance(Duration.ofMinutes(10));

        assertThat(gate.isCapped(USER)).isTrue();
        assertThat(gate.claim(USER, betweenTheTwoCaps)).isEqualTo(Claim.SESSION_ENDED);
    }

    @Test
    @DisplayName("after the window the count starts from zero")
    void should_startFromZero_when_windowOver() {
        Instant oldToken = now.get();
        advance(Duration.ofSeconds(1));
        fail(CAP);

        advance(LoginFailureLimiter.LOCK_WINDOW);

        assertThat(gate.isCapped(USER)).isFalse();
        assertThat(gate.claim(USER, oldToken)).isEqualTo(Claim.ADMITTED);
        assertThat(gate.settle(USER, false)).isFalse();
    }

    @Test
    @DisplayName("the cap time is reported in microseconds, and only at the cap")
    void should_reportCapTimeInMicroseconds_only_whileAtCap() {
        now.set(now.get().plusNanos(1_234_567));
        fail(CAP - 1);
        assertThat(gate.cappedAt(USER)).isEmpty();

        fail(1);

        assertThat(gate.cappedAt(USER)).contains(now.get().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    }

    @Test
    @DisplayName("one account's cap does not affect another")
    void should_keepAccountsApart() {
        fail(CAP);

        assertThat(gate.claim(UUID.randomUUID(), now.get())).isEqualTo(Claim.ADMITTED);
    }
}
