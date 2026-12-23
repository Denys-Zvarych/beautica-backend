package com.beautica.auth.social;

import com.beautica.auth.AuthResponseBuilder;
import com.beautica.auth.TokensValidAfterCache;
import com.beautica.auth.dto.AuthResponse;
import com.beautica.auth.social.dto.IdentityResponse;
import com.beautica.auth.social.apple.AppleSignInService;
import com.beautica.auth.social.dto.LinkAppleRequest;
import com.beautica.auth.social.dto.LinkIdentityRequest;
import com.beautica.auth.social.dto.UnlinkIdentityRequest;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.exception.SocialAuthException;
import com.beautica.common.exception.VerificationException;
import com.beautica.auth.social.dto.ReauthTokenDto;
import com.beautica.user.CurrentPasswordRow;
import com.beautica.user.RefreshTokenRepository;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import com.beautica.user.security.ContactChangeNotifier;
import com.beautica.user.security.ReauthCheck;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * B673 (AUTH-105, AUTH-106) — the signed-in user's sign-in methods: list, link Google, unlink a provider.
 *
 * <p>Every mutation has the same shape, like {@code SocialLinkLoginService}: the slow, row-lock-free work first — the
 * step-up proof ({@link ReauthCheck}: BCrypt, or a provider token whose keys may be fetched over the network, AUTH-108)
 * and the new provider token — then ONE short transaction that takes the {@code users} row lock
 * ({@code SELECT … FOR UPDATE}, D11) and re-reads everything it decides on. That lock is the one the unlink, the link,
 * the reset-password write and the three account deletions all take, so any pair of them is serialised: the
 * last-method check ({@code hasPassword + identityCount > 1}) can never be raced to zero methods.
 *
 * <p>The mutations carry no {@code @Transactional}: even {@code NOT_SUPPORTED} opens a synchronization scope that keeps
 * the pre-read's connection bound until the method returns, i.e. across verification and the Apple code exchange. The
 * pre-reads run in their own short read-only transaction.
 *
 * <p>The step-up basis is re-checked under the lock: when the account gained or lost its password between the
 * pre-read and the lock, the proof the caller sent no longer matches what the account needs and the call is the same
 * 400 as a wrong proof (the app re-reads {@code hasPassword} and asks again).
 */
@Service
public class IdentityService {

    private static final String STEP_UP_KEY_PREFIX = "identity-step-up:";

    private final UserIdentityRepository identityRepository;
    private final UserRepository userRepository;
    private final SocialProviderGate gate;
    private final GoogleTokenVerifier googleTokenVerifier;
    private final AppleSignInService appleSignInService;
    private final ProviderRevocationQueue revocationQueue;
    private final AuthReplayGuard replayGuard;
    private final ReauthCheck reauthCheck;
    private final SocialIdentityLinker identityLinker;
    private final ContactChangeNotifier contactChangeNotifier;
    private final AuthResponseBuilder authResponseBuilder;
    private final RefreshTokenRepository refreshTokenRepository;
    private final TokensValidAfterCache tokensValidAfterCache;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final MeterRegistry meterRegistry;

    public IdentityService(UserIdentityRepository identityRepository, UserRepository userRepository,
                           SocialProviderGate gate, GoogleTokenVerifier googleTokenVerifier,
                           AppleSignInService appleSignInService, ProviderRevocationQueue revocationQueue,
                           AuthReplayGuard replayGuard, ReauthCheck reauthCheck, SocialIdentityLinker identityLinker,
                           ContactChangeNotifier contactChangeNotifier, AuthResponseBuilder authResponseBuilder,
                           RefreshTokenRepository refreshTokenRepository, TokensValidAfterCache tokensValidAfterCache,
                           Clock clock, PlatformTransactionManager txManager, MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        this.identityRepository = identityRepository;
        this.userRepository = userRepository;
        this.gate = gate;
        this.googleTokenVerifier = googleTokenVerifier;
        this.appleSignInService = appleSignInService;
        this.revocationQueue = revocationQueue;
        this.replayGuard = replayGuard;
        this.reauthCheck = reauthCheck;
        this.identityLinker = identityLinker;
        this.contactChangeNotifier = contactChangeNotifier;
        this.authResponseBuilder = authResponseBuilder;
        this.refreshTokenRepository = refreshTokenRepository;
        this.tokensValidAfterCache = tokensValidAfterCache;
        this.clock = clock;
        this.tx = new TransactionTemplate(txManager);
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
    }

    /** The caller's own identities, masked, oldest first. Never takes a user id from the request. */
    @Transactional(readOnly = true)
    public List<IdentityResponse> list(UUID userId) {
        return identityRepository.findAllByUserId(userId).stream()
                .sorted(Comparator.comparing(UserIdentity::getCreatedAt))
                .map(IdentityResponse::from)
                .toList();
    }

    /**
     * Links a Google account to the caller (D2). Link does not end sessions.
     *
     * @throws VerificationException 400 {@code CURRENT_PASSWORD_INVALID} / {@code REAUTH_INVALID}
     * @throws SocialAuthException   400 {@code SOCIAL_TOKEN_INVALID} (bad, stale or replayed token — never 401 here),
     *                               403 {@code SOCIAL_PROVIDER_DISABLED}, 409 {@code IDENTITY_IN_USE} /
     *                               {@code IDENTITY_ALREADY_LINKED}
     * @throws SocialProviderUnavailableException 503 when Google's keys are unreachable
     */
    public IdentityResponse linkGoogle(UUID userId, String network, LinkIdentityRequest request) {
        gate.requireEnabled(SocialProvider.GOOGLE);
        CurrentPasswordRow row = readTx.execute(status -> readStepUpBasis(userId));
        requireStepUp(userId, network, row.passwordHash(), request.currentPassword(), request.reauthToken());
        SocialProfile profile = verifyGoogleToken(request.idToken());
        String preReadHash = row.passwordHash();
        return tx.execute(status -> linkLocked(userId, preReadHash, ReplayGuardKind.GOOGLE_ID_TOKEN, profile,
                SocialSignInExtras.NONE));
    }

    /**
     * B674 (AUTH-105, AUTH-109) — links Apple to the caller: the Google shape plus the server nonce and the code
     * exchange ({@link AppleSignInService#prepare}). Same errors as {@link #linkGoogle}; the Apple verifier's 401 is a
     * 400 {@code SOCIAL_TOKEN_INVALID} here.
     */
    public IdentityResponse linkApple(UUID userId, String network, LinkAppleRequest request) {
        gate.requireEnabled(SocialProvider.APPLE);
        CurrentPasswordRow row = readTx.execute(status -> readStepUpBasis(userId));
        requireStepUp(userId, network, row.passwordHash(), request.currentPassword(), request.reauthToken());
        AppleSignInService.Prepared prepared = prepareApple(request);
        String preReadHash = row.passwordHash();
        try {
            return tx.execute(status -> linkLocked(userId, preReadHash, ReplayGuardKind.APPLE_ID_TOKEN,
                    prepared.profile(), prepared.extras()));
        } catch (RuntimeException e) {
            appleSignInService.discard(prepared);
            throw e;
        }
    }

    private AppleSignInService.Prepared prepareApple(LinkAppleRequest request) {
        try {
            return appleSignInService.prepare(request.identityToken(), request.authorizationCode(),
                    request.rawNonce(), null, null);
        } catch (SocialTokenInvalidException e) {
            throw rejected(e.reason());
        }
    }

    /**
     * Unlinks {@code provider} from the caller and ends every session (D3): in one transaction the identity is
     * deleted, {@code tokens_valid_after} is stamped, every refresh token is deleted and a fresh pair is issued for the
     * calling device. Allowed while the provider's flag is off (AUTH-119).
     *
     * @param providerPath the raw path value; anything but a provider name is a 404 (D10)
     * @throws NotFoundException   404 for an unknown provider value
     * @throws SocialAuthException 404 {@code IDENTITY_NOT_FOUND}, 409 {@code LAST_SIGN_IN_METHOD}
     * @throws VerificationException 400 {@code CURRENT_PASSWORD_INVALID} / {@code REAUTH_INVALID}
     */
    public AuthResponse unlink(UUID userId, String network, String providerPath, UnlinkIdentityRequest request) {
        SocialProvider provider = parseProvider(providerPath);
        CurrentPasswordRow row = readTx.execute(status -> {
            if (!identityRepository.existsByUserIdAndProvider(userId, provider)) {
                throw new SocialAuthException(SocialAuthException.Code.IDENTITY_NOT_FOUND);
            }
            return readStepUpBasis(userId);
        });
        requireStepUp(userId, network, row.passwordHash(), request.currentPassword(), request.reauthToken());
        String preReadHash = row.passwordHash();
        return tx.execute(status -> unlinkLocked(userId, provider, preReadHash));
    }

    private IdentityResponse linkLocked(UUID userId, String preReadHash, ReplayGuardKind guard, SocialProfile profile,
                                        SocialSignInExtras extras) {
        User user = lockUser(userId);
        assertStepUpBasisUnchanged(user, preReadHash);
        if (!replayGuard.firstUseIdToken(guard, profile.tokenSignature(), profile.replayGuardExpiry())) {
            throw rejected(SocialTokenInvalidException.Reason.REPLAY);
        }
        UserIdentity identity = identityLinker.link(userId, profile, extras);
        contactChangeNotifier.identityLinked(user, identity.getProvider(), identity.getEmail());
        return IdentityResponse.from(identity);
    }

    private AuthResponse unlinkLocked(UUID userId, SocialProvider provider, String preReadHash) {
        User user = lockUser(userId);
        assertStepUpBasisUnchanged(user, preReadHash);
        UserIdentity identity = identityRepository.findByUserIdAndProvider(userId, provider)
                .orElseThrow(() -> new SocialAuthException(SocialAuthException.Code.IDENTITY_NOT_FOUND));
        long methods = (user.hasPassword() ? 1 : 0) + identityRepository.countByUserId(userId);
        if (methods <= 1) {
            throw new SocialAuthException(SocialAuthException.Code.LAST_SIGN_IN_METHOD);
        }
        revocationQueue.enqueueForIdentity(identity); // D7: same transaction; a failure to queue never blocks the unlink
        identityRepository.delete(identity);
        identityRepository.flush();
        // I5: full-precision stamp (an old token minted in the same wall-second is rejected). The caller's fresh access
        // token is issued with iat = the stamp rounded UP to a whole second, so the filter accepts it.
        Instant stamp = clock.instant();
        user.setTokensValidAfter(stamp);
        refreshTokenRepository.deleteByUserId(userId);
        tokensValidAfterCache.invalidateAfterCommit(userId);
        contactChangeNotifier.identityUnlinked(user, provider, identity.getEmail());
        return authResponseBuilder.buildAuthResponse(user, roundUpToSecond(stamp));
    }

    private static Instant roundUpToSecond(Instant stamp) {
        Instant floor = stamp.truncatedTo(ChronoUnit.SECONDS);
        return floor.equals(stamp) ? stamp : floor.plusSeconds(1);
    }

    private static SocialProvider parseProvider(String providerPath) {
        for (SocialProvider candidate : SocialProvider.values()) {
            if (candidate.name().equalsIgnoreCase(providerPath)) {
                return candidate;
            }
        }
        throw new NotFoundException("Not found");
    }

    private CurrentPasswordRow readStepUpBasis(UUID userId) {
        return userRepository.findCurrentPasswordRow(userId)
                .orElseThrow(() -> new NotFoundException("User not found"));
    }

    private void requireStepUp(UUID userId, String network, String passwordHash, String currentPassword,
                               ReauthTokenDto reauthToken) {
        // S1: own lockout per (account, network), separate from AUTH-D19 — see ReauthCheck#verifyScoped.
        ReauthCheck.Result result = reauthCheck.verifyScoped(
                userId, STEP_UP_KEY_PREFIX + userId + ":" + network, passwordHash, currentPassword, reauthToken);
        if (!result.accepted()) {
            throw new VerificationException(result.failureCode());
        }
    }

    private SocialProfile verifyGoogleToken(String idToken) {
        try {
            return googleTokenVerifier.verify(idToken);
        } catch (SocialTokenInvalidException e) {
            throw rejected(e.reason());
        }
    }

    /** The signed-in shape of a refused provider token: 400 (never 401), recorded as {@code route=LINK}. */
    private SocialAuthException rejected(SocialTokenInvalidException.Reason reason) {
        SocialTokenRejections.record(meterRegistry, SocialTokenRejections.Route.LINK, reason);
        return new SocialAuthException(SocialAuthException.Code.SOCIAL_TOKEN_INVALID);
    }

    private User lockUser(UUID userId) {
        return userRepository.findByIdForUpdate(userId).orElseThrow(() -> new NotFoundException("User not found"));
    }

    /** S4: the proof was checked against {@code preReadHash}; if the stored hash changed since, that proof is void. */
    private static void assertStepUpBasisUnchanged(User user, String preReadHash) {
        if (!Objects.equals(normalize(user.getPasswordHash()), normalize(preReadHash))) {
            throw new VerificationException(user.hasPassword()
                    ? VerificationException.Code.CURRENT_PASSWORD_INVALID
                    : VerificationException.Code.REAUTH_INVALID);
        }
    }

    private static String normalize(String hash) {
        return hash == null || hash.isBlank() ? null : hash;
    }
}
