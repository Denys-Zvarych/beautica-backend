package com.beautica.user.security;

import com.beautica.auth.social.AuthReplayGuard;
import com.beautica.auth.social.GoogleTokenVerifier;
import com.beautica.auth.social.ReplayGuardKind;
import com.beautica.auth.social.SocialProfile;
import com.beautica.auth.social.SocialProvider;
import com.beautica.auth.social.SocialTokenInvalidException;
import com.beautica.auth.social.SocialTokenInvalidException.Reason;
import com.beautica.auth.social.SocialTokenRejections;
import com.beautica.auth.social.UserIdentity;
import com.beautica.auth.social.UserIdentityRepository;
import com.beautica.auth.social.apple.AppleTokenVerifier;
import com.beautica.auth.social.dto.ReauthTokenDto;
import com.beautica.common.exception.VerificationException;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * B672 (D8, AUTH-108) — step-up for the AUTH-D19 call sites (phone change verify, email verify; B673's link and
 * unlink). Replaces direct {@link CurrentPasswordCheck} use:
 *
 * <ul>
 *   <li>an account WITH a password proves it with that password exactly as before; a {@code reauthToken} alone is the
 *       same failure as a wrong password ({@link Result#PASSWORD_INVALID}, 400 {@code CURRENT_PASSWORD_INVALID});</li>
 *   <li>an account with NO password sends a fresh provider ID token instead: {@code iat} within
 *       {@code reauth-max-age} (5 min), the SAME {@code sub} of an identity linked to THIS account, single use
 *       (replay guard, expiry {@code exp + skew}); anything else is {@link Result#REAUTH_INVALID} (400
 *       {@code REAUTH_INVALID}). A no-password account sending a password gets {@code PASSWORD_INVALID} (D7).</li>
 * </ul>
 * The provider flag deliberately does NOT gate this (AUTH-119; B674: an Apple token is verified with the Apple verifier,
 * replay kind {@code APPLE_ID_TOKEN}, even while Apple is switched off). A JWKS outage is a 503 (AUTH-120), not a refusal.
 * Call it BEFORE any row lock: the token check may fetch the provider's keys over the network.
 */
@Component
public class ReauthCheck {

    /** The outcome; {@link #failureCode()} maps a refusal to the 400 the verify endpoints answer. */
    public enum Result {
        OK(null),
        PASSWORD_INVALID(VerificationException.Code.CURRENT_PASSWORD_INVALID),
        /** B689 (D16) — {@link #verifyScoped} only: the same 400, and the caller ends every session. */
        PASSWORD_INVALID_ACCOUNT_CAP(VerificationException.Code.CURRENT_PASSWORD_INVALID),
        REAUTH_INVALID(VerificationException.Code.REAUTH_INVALID),
        /** B689 (D23) — {@link #verifyScoped} only: the session is over; the caller answers 401. */
        SESSION_ENDED(null);

        private final VerificationException.Code failureCode;

        Result(VerificationException.Code failureCode) {
            this.failureCode = failureCode;
        }

        public boolean accepted() {
            return this == OK;
        }

        /** @return the 400 code of a refusal; never called for {@link #OK} or {@link #SESSION_ENDED} */
        public VerificationException.Code failureCode() {
            return failureCode;
        }
    }

    private final CurrentPasswordCheck currentPasswordCheck;
    private final GoogleTokenVerifier googleTokenVerifier;
    private final AppleTokenVerifier appleTokenVerifier;
    private final UserIdentityRepository identityRepository;
    private final AuthReplayGuard replayGuard;
    private final MeterRegistry meterRegistry;

    public ReauthCheck(CurrentPasswordCheck currentPasswordCheck, GoogleTokenVerifier googleTokenVerifier,
                       AppleTokenVerifier appleTokenVerifier, UserIdentityRepository identityRepository,
                       AuthReplayGuard replayGuard, MeterRegistry meterRegistry) {
        this.currentPasswordCheck = currentPasswordCheck;
        this.googleTokenVerifier = googleTokenVerifier;
        this.appleTokenVerifier = appleTokenVerifier;
        this.identityRepository = identityRepository;
        this.replayGuard = replayGuard;
        this.meterRegistry = meterRegistry;
    }

    /**
     * @param passwordHash    the account's hash from the non-locking pre-read; {@code null} = no password
     * @param currentPassword the password the client sent, or {@code null}
     * @param reauthToken     the provider token the client sent, or {@code null}
     * @throws com.beautica.auth.social.SocialProviderUnavailableException 503 when a token must be checked and the
     *         provider's keys are unreachable
     */
    public Result verify(UUID userId, String passwordHash, String currentPassword, ReauthTokenDto reauthToken) {
        return verifyInternal(userId, null, passwordHash, currentPassword, reauthToken);
    }

    /**
     * The identity step-up (link / unlink): as {@link #verify}, but wrong passwords count in the account's step-up
     * count (B689 D16), never in the AUTH-D19 lockout.
     *
     * @param tokenIssuedAt {@code iat} of the caller's access token
     */
    public Result verifyScoped(UUID userId, Instant tokenIssuedAt, String passwordHash, String currentPassword,
                               ReauthTokenDto reauthToken) {
        return verifyInternal(userId, Objects.requireNonNull(tokenIssuedAt), passwordHash, currentPassword,
                reauthToken);
    }

    /** {@code tokenIssuedAt == null}: the AUTH-D19 path. */
    private Result verifyInternal(UUID userId, Instant tokenIssuedAt, String passwordHash, String currentPassword,
                                  ReauthTokenDto reauthToken) {
        boolean hasPassword = passwordHash != null && !passwordHash.isBlank();
        if (!hasPassword && reauthToken != null) {
            return tokenAccepted(userId, reauthToken) ? Result.OK : Result.REAUTH_INVALID;
        }
        boolean passwordSent = currentPassword != null && !currentPassword.isEmpty();
        if (!hasPassword && !passwordSent) {
            return Result.REAUTH_INVALID;
        }
        if (tokenIssuedAt == null) {
            return currentPasswordCheck.verify(userId, passwordHash, currentPassword)
                    ? Result.OK : Result.PASSWORD_INVALID;
        }
        return switch (currentPasswordCheck.verifyScoped(
                userId, tokenIssuedAt, passwordHash, currentPassword)) {
            case MATCHED -> Result.OK;
            case REFUSED -> Result.PASSWORD_INVALID;
            case REFUSED_AT_ACCOUNT_CAP -> Result.PASSWORD_INVALID_ACCOUNT_CAP;
            case SESSION_ENDED -> Result.SESSION_ENDED;
        };
    }

    /** Only the password path — the under-lock re-check of an account that turned out to have a password. */
    public Result verifyPasswordOnly(UUID userId, String passwordHash, String currentPassword) {
        return verify(userId, passwordHash, currentPassword, null);
    }

    private boolean tokenAccepted(UUID userId, ReauthTokenDto reauthToken) {
        SocialProvider provider = reauthToken.provider();
        SocialProfile profile;
        try {
            profile = switch (provider) {
                case GOOGLE -> googleTokenVerifier.verifyForReauth(reauthToken.token());
                case APPLE -> appleTokenVerifier.verifyForReauth(reauthToken.token());
            };
        } catch (SocialTokenInvalidException e) {
            return rejected(e.reason());
        }
        boolean linkedToThisAccount = identityRepository.findByProviderAndSubject(provider, profile.subject())
                .map(UserIdentity::getUserId)
                .filter(userId::equals)
                .isPresent();
        if (!linkedToThisAccount) {
            return rejected(Reason.SUBJECT_NOT_LINKED);
        }
        boolean firstUse = replayGuard.firstUseIdToken(guardKind(provider), profile.tokenSignature(),
                profile.replayGuardExpiry());
        return firstUse || rejected(Reason.REPLAY);
    }

    private boolean rejected(Reason reason) {
        SocialTokenRejections.record(meterRegistry, SocialTokenRejections.Route.REAUTH, reason);
        return false;
    }

    private static ReplayGuardKind guardKind(SocialProvider provider) {
        return provider == SocialProvider.APPLE ? ReplayGuardKind.APPLE_ID_TOKEN : ReplayGuardKind.GOOGLE_ID_TOKEN;
    }
}
