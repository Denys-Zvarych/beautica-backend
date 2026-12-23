package com.beautica.user.security;

import com.beautica.auth.LoginFailureLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * B516 (AUTH-D19) — "is this the account's current password?" for the verify step of a phone change and an email add
 * / change. A missing password, or an account with no password hash (a future social-only account, B506), never
 * matches. The raw value is only handed to the encoder — never stored or logged.
 *
 * <p>Audit-fix cycle 2 (security) — ONE per-account cumulative lockout shared by the phone and the email path, so
 * fresh codes do not buy fresh password guesses: REUSE-FIRST, the AUTH-08 {@link LoginFailureLimiter} with the same
 * threshold and window ({@value LoginFailureLimiter#MAX_FAILURES} wrong passwords per 15 min, the window restarting
 * on each failure), kept in the limiter's own per-account cache (cycle 3), so a login-failure flood cannot evict
 * it. An attempt is claimed atomically BEFORE BCrypt and cleared only by a correct password, so concurrent
 * requests share the same {@value LoginFailureLimiter#MAX_FAILURES} checks. Once locked, every answer — even for the
 * correct password — is "no match", without running BCrypt.
 */
@Component
public class CurrentPasswordCheck {

    private static final Logger log = LoggerFactory.getLogger(CurrentPasswordCheck.class);

    /** The lockout is per ACCOUNT, not per client IP: the caller is already signed in as that account. */
    private static final String KEY_PREFIX = "current-password:";

    /** B689 (D16) — the outcome of an identity step-up password check. */
    public enum ScopedOutcome {
        MATCHED,
        REFUSED,
        /** Refused, and the account's count over all networks is at the cap: end every session. */
        REFUSED_AT_ACCOUNT_CAP,
        /** The cap already ended this session: nothing was checked or counted. */
        SESSION_ENDED
    }

    private final PasswordEncoder passwordEncoder;
    private final LoginFailureLimiter failureLimiter;
    /** B689 (D16) — every wrong identity step-up password of one account, from any network. */
    private final StepUpAttemptGate stepUpGate;

    @Autowired
    public CurrentPasswordCheck(PasswordEncoder passwordEncoder, LoginFailureLimiter failureLimiter, Clock clock) {
        this(passwordEncoder, failureLimiter, new StepUpAttemptGate(clock));
    }

    CurrentPasswordCheck(PasswordEncoder passwordEncoder, LoginFailureLimiter failureLimiter,
                         StepUpAttemptGate stepUpGate) {
        this.passwordEncoder = passwordEncoder;
        this.failureLimiter = failureLimiter;
        this.stepUpGate = stepUpGate;
    }

    /**
     * Checks {@code rawPassword} against {@code passwordHash} (read WITHOUT a row lock — BCrypt must not run under
     * one) and counts the result against the account's shared lockout.
     *
     * @return {@code true} only for the correct password on an account that is not locked out
     */
    public boolean verify(UUID userId, String passwordHash, String rawPassword) {
        return check(failureLimiter, KEY_PREFIX + userId, passwordHash, rawPassword);
    }

    /**
     * B689 (D16) — the identity step-up check (link / unlink). One account-wide count over every network: the guess is
     * claimed before BCrypt, so parallel requests never check more than the cap between them. Neither reads nor feeds
     * the AUTH-D19 lockout of {@link #verify}. An encoder failure is a counted refusal, so that the session end of the
     * cap still runs.
     *
     * @param tokenIssuedAt {@code iat} of the caller's access token
     */
    public ScopedOutcome verifyScoped(UUID userId, Instant tokenIssuedAt, String passwordHash, String rawPassword) {
        switch (stepUpGate.claim(userId, tokenIssuedAt)) {
            case REFUSED -> {
                return ScopedOutcome.REFUSED;
            }
            case SESSION_ENDED -> {
                return ScopedOutcome.SESSION_ENDED;
            }
            case ADMITTED -> {
                // checked below
            }
        }
        boolean matched = false;
        boolean atCap = false;
        try {
            matched = matches(passwordHash, rawPassword);
        } catch (RuntimeException e) {
            log.warn("step_up_password_check_failed reason={}", e.getClass().getSimpleName());
        } finally {
            atCap = stepUpGate.settle(userId, matched);
        }
        if (matched) {
            return ScopedOutcome.MATCHED;
        }
        return atCap ? ScopedOutcome.REFUSED_AT_ACCOUNT_CAP : ScopedOutcome.REFUSED;
    }

    /** B689 (D16) — when the identity step-up count of the account reached the cap; empty below it. Read-only. */
    public Optional<Instant> stepUpCappedAt(UUID userId) {
        return stepUpGate.cappedAt(userId);
    }

    /**
     * B689 (D3 step 1b, D16) — whether a provider link made now must never set the email: the identity step-up count
     * over all networks is at the cap, or the AUTH-D19 lockout of {@link #verify} is engaged. Read-only.
     */
    public boolean isAdoptionLocked(UUID userId) {
        return stepUpGate.isCapped(userId) || failureLimiter.isAccountLocked(KEY_PREFIX + userId);
    }

    private boolean check(LoginFailureLimiter limiter, String key, String passwordHash, String rawPassword) {
        if (!limiter.tryAcquireAccountAttempt(key)) {
            return false;
        }
        boolean matches = matches(passwordHash, rawPassword);
        if (matches) {
            limiter.resetAccount(key);
        }
        return matches;
    }

    private boolean matches(String passwordHash, String rawPassword) {
        return rawPassword != null && !rawPassword.isEmpty() && passwordHash != null
                && passwordEncoder.matches(rawPassword, passwordHash);
    }
}
