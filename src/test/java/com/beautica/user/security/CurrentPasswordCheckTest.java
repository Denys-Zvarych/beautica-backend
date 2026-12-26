package com.beautica.user.security;

import com.beautica.auth.LoginFailureLimiter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@DisplayName("CurrentPasswordCheck — the AUTH-D19 password gate on a phone / email change (B516)")
class CurrentPasswordCheckTest {

    private static final String PASSWORD = "test-password";
    private static final String WRONG = "Wr0ng!Passw0rd#";
    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder(4);
    private static final String HASH = ENCODER.encode(PASSWORD);
    private static final UUID USER_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final Instant NOW = Instant.parse("2026-11-20T10:00:00Z");

    private final MutableClock clock = new MutableClock(NOW);
    private final CurrentPasswordCheck check = new CurrentPasswordCheck(ENCODER, new LoginFailureLimiter(clock), clock);

    private void failTimes(UUID userId, int times) {
        for (int i = 0; i < times; i++) {
            check.verify(userId, HASH, WRONG);
        }
    }

    @Test
    @DisplayName("the account's own password matches")
    void should_match_when_passwordIsCurrent() {
        assertThat(check.verify(USER_ID, HASH, PASSWORD)).isTrue();
    }

    @Test
    @DisplayName("a different password does not match")
    void should_notMatch_when_passwordWrong() {
        assertThat(check.verify(USER_ID, HASH, WRONG)).isFalse();
    }

    @Test
    @DisplayName("a missing password never matches")
    void should_notMatch_when_passwordNull() {
        assertThat(check.verify(USER_ID, HASH, null)).isFalse();
    }

    @Test
    @DisplayName("an empty password never matches")
    void should_notMatch_when_passwordEmpty() {
        assertThat(check.verify(USER_ID, ENCODER.encode(""), "")).as("even if the stored hash is of \"\"").isFalse();
    }

    @Test
    @DisplayName("an account without a password hash (social-only, B506) never matches")
    void should_notMatch_when_accountHasNoPasswordHash() {
        assertThat(check.verify(USER_ID, null, PASSWORD)).isFalse();
    }

    @Test
    @DisplayName("after 10 wrong passwords the account is locked: even the correct password is refused")
    void should_refuseCorrectPassword_when_accountLockedAfterMaxFailures() {
        failTimes(USER_ID, LoginFailureLimiter.MAX_FAILURES);

        boolean result = check.verify(USER_ID, HASH, PASSWORD);

        assertThat(result).isFalse();
    }

    @Test
    @DisplayName("9 wrong passwords do not lock the account yet")
    void should_acceptCorrectPassword_when_belowMaxFailures() {
        failTimes(USER_ID, LoginFailureLimiter.MAX_FAILURES - 1);

        boolean result = check.verify(USER_ID, HASH, PASSWORD);

        assertThat(result).isTrue();
    }

    @Test
    @DisplayName("the correct password clears the count, so earlier failures do not add up with later ones")
    void should_clearFailures_when_correctPasswordAccepted() {
        failTimes(USER_ID, LoginFailureLimiter.MAX_FAILURES - 1);
        check.verify(USER_ID, HASH, PASSWORD);
        failTimes(USER_ID, LoginFailureLimiter.MAX_FAILURES - 1);

        boolean result = check.verify(USER_ID, HASH, PASSWORD);

        assertThat(result).isTrue();
    }

    @Test
    @DisplayName("the lock lifts 15 minutes after the last failure")
    void should_acceptCorrectPassword_when_lockWindowPassed() {
        failTimes(USER_ID, LoginFailureLimiter.MAX_FAILURES);
        clock.advance(LoginFailureLimiter.LOCK_WINDOW.plusSeconds(1));

        boolean result = check.verify(USER_ID, HASH, PASSWORD);

        assertThat(result).isTrue();
    }

    @Test
    @DisplayName("the lock is per account: another account is not affected")
    void should_acceptOtherAccount_when_oneAccountLocked() {
        failTimes(USER_ID, LoginFailureLimiter.MAX_FAILURES);

        boolean result = check.verify(UUID.randomUUID(), HASH, PASSWORD);

        assertThat(result).isTrue();
    }

    private CurrentPasswordCheck.ScopedOutcome stepUp(Instant tokenIssuedAt, String password) {
        return check.verifyScoped(USER_ID, tokenIssuedAt, HASH, password);
    }

    /** A step-up with a token issued just now, i.e. a session signed in after any earlier cap. */
    private CurrentPasswordCheck.ScopedOutcome stepUp(String password) {
        return stepUp(clock.instant(), password);
    }

    private void wrongStepUps(int times) {
        for (int i = 0; i < times; i++) {
            stepUp(WRONG);
        }
    }

    @Test
    @DisplayName("S1: the step-up count neither reads nor feeds the per-account AUTH-D19 lockout")
    void should_keepScopedAndAccountLockoutsSeparate() {
        failTimes(USER_ID, LoginFailureLimiter.MAX_FAILURES);
        CurrentPasswordCheck.ScopedOutcome scopedWhileAccountLocked = stepUp(PASSWORD);
        UUID other = UUID.randomUUID();
        for (int i = 0; i < LoginFailureLimiter.MAX_FAILURES; i++) {
            check.verifyScoped(other, clock.instant(), HASH, WRONG);
        }

        boolean accountCheckAfterScopedCap = check.verify(other, HASH, PASSWORD);

        assertThat(scopedWhileAccountLocked).isEqualTo(CurrentPasswordCheck.ScopedOutcome.MATCHED);
        assertThat(accountCheckAfterScopedCap).isTrue();
    }

    @Test
    @DisplayName("B689 D16: 9 wrong, a correct one, a 10th wrong: the correct one never reset the count")
    void should_reachAccountCap_when_correctPasswordInBetween() {
        for (int i = 0; i < LoginFailureLimiter.MAX_FAILURES - 1; i++) {
            assertThat(stepUp(WRONG)).isEqualTo(CurrentPasswordCheck.ScopedOutcome.REFUSED);
        }
        assertThat(stepUp(PASSWORD)).isEqualTo(CurrentPasswordCheck.ScopedOutcome.MATCHED);
        assertThat(check.isAdoptionLocked(USER_ID)).isFalse();

        CurrentPasswordCheck.ScopedOutcome tenth = stepUp(WRONG);

        assertThat(tenth).isEqualTo(CurrentPasswordCheck.ScopedOutcome.REFUSED_AT_ACCOUNT_CAP);
        assertThat(check.isAdoptionLocked(USER_ID)).isTrue();
        assertThat(check.isAdoptionLocked(UUID.randomUUID())).isFalse();
    }

    @Test
    @DisplayName("B689 D16: at the cap the correct password of a newer session matches; the count stays")
    void should_matchFreshSession_when_atCap() {
        wrongStepUps(LoginFailureLimiter.MAX_FAILURES);
        clock.advance(java.time.Duration.ofSeconds(1));

        CurrentPasswordCheck.ScopedOutcome result = stepUp(PASSWORD);

        assertThat(result).isEqualTo(CurrentPasswordCheck.ScopedOutcome.MATCHED);
        assertThat(check.isAdoptionLocked(USER_ID)).isTrue();
        assertThat(stepUp(WRONG)).isEqualTo(CurrentPasswordCheck.ScopedOutcome.REFUSED_AT_ACCOUNT_CAP);
    }

    @Test
    @DisplayName("B689 D16: a wrong password from a fresh session at the cap restarts the window")
    void should_restartAccountWindow_when_wrongAtCap() {
        wrongStepUps(LoginFailureLimiter.MAX_FAILURES);
        clock.advance(java.time.Duration.ofMinutes(10));

        CurrentPasswordCheck.ScopedOutcome eleventh = stepUp(WRONG);
        clock.advance(java.time.Duration.ofMinutes(10));

        assertThat(eleventh).isEqualTo(CurrentPasswordCheck.ScopedOutcome.REFUSED_AT_ACCOUNT_CAP);
        assertThat(check.isAdoptionLocked(USER_ID)).isTrue();
        clock.advance(java.time.Duration.ofMinutes(15));
        assertThat(check.isAdoptionLocked(USER_ID)).isFalse();
    }

    @Test
    @DisplayName("B689 D16: the cap time is empty below the cap and after the window")
    void should_reportCapTime_only_whileAtCap() {
        wrongStepUps(LoginFailureLimiter.MAX_FAILURES - 1);
        assertThat(check.stepUpCappedAt(USER_ID)).isEmpty();

        wrongStepUps(1);

        assertThat(check.stepUpCappedAt(USER_ID)).contains(NOW);
        clock.advance(LoginFailureLimiter.LOCK_WINDOW);
        assertThat(check.stepUpCappedAt(USER_ID)).isEmpty();
    }

    @Test
    @DisplayName("B689 D16/D23: a session older than the cap is over: no password check, not counted")
    void should_answerSessionEnded_when_tokenOlderThanCap() {
        Instant oldToken = clock.instant();
        clock.advance(java.time.Duration.ofSeconds(1));
        for (int i = 0; i < LoginFailureLimiter.MAX_FAILURES; i++) {
            stepUp(oldToken, WRONG);
        }
        clock.advance(java.time.Duration.ofMinutes(10));

        CurrentPasswordCheck.ScopedOutcome result = stepUp(oldToken, PASSWORD);
        clock.advance(java.time.Duration.ofMinutes(6));

        assertThat(result).isEqualTo(CurrentPasswordCheck.ScopedOutcome.SESSION_ENDED);
        assertThat(check.isAdoptionLocked(USER_ID)).as("the refusal did not restart the window").isFalse();
    }

    @Test
    @DisplayName("B689 D16: the AUTH-D19 lockout also locks adoption")
    void should_lockAdoption_when_currentPasswordLockoutEngaged() {
        failTimes(USER_ID, LoginFailureLimiter.MAX_FAILURES);

        assertThat(check.isAdoptionLocked(USER_ID)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("B689 D16 burst: 40 parallel step-ups share 10 guesses")
    void should_shareTenGuesses_when_fortyParallelStepUps(boolean oneCorrect) throws Exception {
        int threads = 40;
        AtomicInteger encoderCalls = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        PasswordEncoder slowEncoder = new BlockingEncoder(encoderCalls, release);
        CurrentPasswordCheck burst = new CurrentPasswordCheck(slowEncoder, new LoginFailureLimiter(clock), clock);
        Instant token = clock.instant();
        clock.advance(java.time.Duration.ofSeconds(1));
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<CurrentPasswordCheck.ScopedOutcome>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            String password = oneCorrect && i == 0 ? PASSWORD : WRONG;
            results.add(pool.submit(() -> {
                start.await();
                return burst.verifyScoped(USER_ID, token, HASH, password);
            }));
        }

        start.countDown();
        // Everyone who is not inside a password check has been answered: nobody else may still reach the encoder.
        await().atMost(java.time.Duration.ofSeconds(5)).until(() ->
                results.stream().filter(Future::isDone).count() == threads - LoginFailureLimiter.MAX_FAILURES);
        release.countDown();
        List<CurrentPasswordCheck.ScopedOutcome> outcomes = new ArrayList<>();
        for (Future<CurrentPasswordCheck.ScopedOutcome> result : results) {
            outcomes.add(result.get(10, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertThat(encoderCalls.get()).isBetween(LoginFailureLimiter.MAX_FAILURES,
                LoginFailureLimiter.MAX_FAILURES + (oneCorrect ? 1 : 0));
        if (!oneCorrect) {
            assertThat(outcomes).filteredOn(o -> o == CurrentPasswordCheck.ScopedOutcome.REFUSED_AT_ACCOUNT_CAP)
                    .hasSize(1);
        }
    }

    private record BlockingEncoder(AtomicInteger calls, CountDownLatch release) implements PasswordEncoder {
        @Override
        public String encode(CharSequence raw) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public boolean matches(CharSequence raw, String encoded) {
            calls.incrementAndGet();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return PASSWORD.contentEquals(raw);
        }
    }

    @Test
    @DisplayName("B689 D16: an encoder failure is a counted refusal; on the 10th guess it reports the cap")
    void should_refuseAndCount_when_encoderThrows() {
        CurrentPasswordCheck broken = new CurrentPasswordCheck(new PasswordEncoder() {
            @Override
            public String encode(CharSequence raw) {
                throw new UnsupportedOperationException("not used");
            }

            @Override
            public boolean matches(CharSequence raw, String encoded) {
                throw new IllegalStateException("boom");
            }
        }, new LoginFailureLimiter(clock), clock);
        Instant token = clock.instant();
        for (int i = 0; i < LoginFailureLimiter.MAX_FAILURES - 1; i++) {
            assertThat(broken.verifyScoped(USER_ID, token, HASH, WRONG))
                    .isEqualTo(CurrentPasswordCheck.ScopedOutcome.REFUSED);
        }

        CurrentPasswordCheck.ScopedOutcome tenth = broken.verifyScoped(USER_ID, token, HASH, WRONG);

        assertThat(tenth).isEqualTo(CurrentPasswordCheck.ScopedOutcome.REFUSED_AT_ACCOUNT_CAP);
        assertThat(broken.isAdoptionLocked(USER_ID)).isTrue();
    }

    @Test
    @DisplayName("concurrent wrong passwords get at most 10 password checks between them")
    void should_capPasswordChecksAtMax_when_manyConcurrentAttempts() throws Exception {
        AtomicInteger encoderCalls = new AtomicInteger();
        PasswordEncoder countingEncoder = new CountingEncoder(encoderCalls);
        CurrentPasswordCheck concurrentCheck =
                new CurrentPasswordCheck(countingEncoder, new LoginFailureLimiter(clock), clock);
        int threads = 40;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return concurrentCheck.verify(USER_ID, HASH, WRONG);
            }));
        }

        start.countDown();
        for (Future<Boolean> result : results) {
            assertThat(result.get(10, TimeUnit.SECONDS)).isFalse();
        }
        pool.shutdown();

        assertThat(encoderCalls.get()).isEqualTo(LoginFailureLimiter.MAX_FAILURES);
    }

    private record CountingEncoder(AtomicInteger calls) implements PasswordEncoder {
        @Override
        public String encode(CharSequence raw) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public boolean matches(CharSequence raw, String encoded) {
            calls.incrementAndGet();
            return false;
        }
    }

    /** A test clock the limiter's Caffeine ticker reads. */
    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(java.time.Duration by) {
            now = now.plus(by);
        }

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
            return now;
        }
    }
}
