package com.beautica.auth.social.apple;

import com.beautica.auth.social.ProviderRevocationQueue;
import com.beautica.auth.social.ReplayGuardKind;
import com.beautica.auth.social.SocialProfile;
import com.beautica.auth.social.SocialProvider;
import com.beautica.auth.social.SocialProviderUnavailableException;
import com.beautica.auth.social.SocialSignInExtras;
import com.beautica.auth.social.SocialSignInService;
import com.beautica.auth.social.SocialTokenInvalidException;
import com.beautica.auth.social.crypto.SocialTokenCipher;
import com.beautica.auth.social.dto.SocialSignInResponse;
import com.beautica.common.observability.ExternalCallFailure;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * B674 (D1–D4) — Apple sign-in orchestration: verify the identity token against the server nonce → redeem the nonce →
 * exchange the authorization code and require the same {@code sub} → hand off to B672's {@link SocialSignInService}
 * core (replay guard, linked sign-in, ticket). NOT transactional itself: the JWKS fetch and the Apple call must never
 * hold a database connection; each DB step runs in its own short transaction.
 *
 * <p>A failed or mismatching exchange never fails the sign-in: the identity just has no refresh token (revocation then
 * falls back to the user revoking in Apple ID settings, TN3194); a WARN with a reason token only is logged and
 * {@code apple.code_exchange{result}} counted (B687).
 */
@Service
public class AppleSignInService {

    private static final Logger log = LoggerFactory.getLogger(AppleSignInService.class);

    /** The verified profile (names from the app) plus the relay flag and the sealed refresh token. */
    public record Prepared(SocialProfile profile, SocialSignInExtras extras) {
    }

    private final AppleTokenVerifier verifier;
    private final AppleNonceService nonceService;
    private final AppleAuthClient client;
    private final SocialTokenCipher cipher;
    private final SocialSignInService signInService;
    private final ProviderRevocationQueue revocationQueue;
    private final MeterRegistry meterRegistry;

    public AppleSignInService(AppleTokenVerifier verifier, AppleNonceService nonceService, AppleAuthClient client,
                              SocialTokenCipher cipher, SocialSignInService signInService,
                              ProviderRevocationQueue revocationQueue, MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        this.verifier = verifier;
        this.nonceService = nonceService;
        this.client = client;
        this.cipher = cipher;
        this.signInService = signInService;
        this.revocationQueue = revocationQueue;
    }

    /**
     * @throws SocialTokenInvalidException        401 on a bad, stale, replayed token, a missing / unknown / reused nonce
     * @throws SocialProviderUnavailableException 503 when Apple's keys are unreachable
     */
    public SocialSignInResponse signIn(String identityToken, String authorizationCode, String rawNonce,
                                       String givenName, String familyName) {
        Prepared prepared = prepare(identityToken, authorizationCode, rawNonce, givenName, familyName);
        try {
            return signInService.signIn(prepared.profile(), ReplayGuardKind.APPLE_ID_TOKEN, prepared.extras());
        } catch (RuntimeException e) {
            discard(prepared);
            throw e;
        }
    }

    /**
     * Revokes the token of a successful code exchange whose sign-in / link then failed (replay, 409, ticket write):
     * queued in its own transaction; a failure to queue is logged and never masks the original error.
     */
    public void discard(Prepared prepared) {
        try {
            revocationQueue.enqueueDiscarded(prepared.profile().subject(), prepared.extras());
        } catch (RuntimeException e) {
            ExternalCallFailure.of("apple", "token_exchange").reason("discard_enqueue_failed").log(log);
        }
    }

    /** Steps 1–3, shared with the Settings link ({@code IdentityService#linkApple}). */
    public Prepared prepare(String identityToken, String authorizationCode, String rawNonce, String givenName,
                            String familyName) {
        AppleTokenVerifier.Verified verified = verifier.verify(identityToken, nonceService.expectedClaim(rawNonce));
        nonceService.consume(rawNonce);
        byte[] sealed = exchangeAndSeal(verified, authorizationCode);
        SocialProfile base = verified.profile();
        SocialProfile profile = new SocialProfile(SocialProvider.APPLE, base.subject(), base.email(),
                base.emailVerified(), givenName, familyName, null, base.issuedAt(), base.expiresAt(),
                base.tokenSignature());
        return new Prepared(profile, new SocialSignInExtras(verified.privateEmail(), sealed,
                sealed == null ? null : verified.clientId()));
    }

    /** @return the sealed refresh token, or null when there is none (counted; a failure is also logged) */
    private byte[] exchangeAndSeal(AppleTokenVerifier.Verified verified, String authorizationCode) {
        if (authorizationCode == null || authorizationCode.isBlank()) {
            countExchange("no_code");
            return null;
        }
        String subject = verified.profile().subject();
        try {
            AppleAuthClient.TokenResponse response = client.exchangeCode(verified.clientId(), authorizationCode);
            AppleTokenVerifier.Verified exchanged = verifier.verifyExchangeToken(response.idToken(),
                    verified.clientId());
            if (!subject.equals(exchanged.profile().subject())) {
                return exchangeFailed("sub_mismatch", "sub_mismatch");
            }
            byte[] sealed = cipher.seal(response.refreshToken(),
                    SocialTokenCipher.aad(SocialProvider.APPLE, subject));
            countExchange("ok");
            return sealed;
        } catch (AppleCallException e) {
            return exchangeFailed(e.reason(),
                    AppleAuthClient.NO_REFRESH_TOKEN.equals(e.reason()) ? e.reason() : "failed");
        } catch (SocialTokenInvalidException e) {
            return exchangeFailed("id_token_invalid", "failed");
        } catch (SocialProviderUnavailableException e) {
            return exchangeFailed("jwks_unavailable", "failed");
        } catch (IllegalStateException e) {
            return exchangeFailed("client_error", "failed");
        }
    }

    /** B687 (D8): the sign-in still succeeds, so a WARN (reason token only) and the counter are the whole signal. */
    private byte[] exchangeFailed(String reason, String result) {
        log.warn("apple_code_exchange_failed reason={}", reason);
        countExchange(result);
        return null;
    }

    private void countExchange(String result) {
        meterRegistry.counter("apple.code_exchange", "result", result).increment();
    }
}
