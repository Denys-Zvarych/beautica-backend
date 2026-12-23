package com.beautica.auth.social;

import com.beautica.auth.AuthResponseBuilder;
import com.beautica.auth.TokensValidAfterCache;
import com.beautica.auth.social.dto.LinkIdentityRequest;
import com.beautica.auth.social.dto.UnlinkIdentityRequest;
import com.beautica.common.exception.VerificationException;
import com.beautica.user.CurrentPasswordRow;
import com.beautica.user.RefreshTokenRepository;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import com.beautica.user.security.ContactChangeNotifier;
import com.beautica.user.security.ReauthCheck;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** B673 (S4) — the step-up basis re-check under the users row lock compares the exact password hash. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("IdentityService — step-up basis re-check under the lock (S4)")
class IdentityServiceTest {

    private static final UUID USER_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final java.time.Instant TOKEN_ISSUED_AT = java.time.Instant.parse("2026-12-23T10:00:00Z");
    private static final String H1 = "$2a$04$hashOneAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private static final String H2 = "$2a$04$hashTwoBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";

    @Mock private UserIdentityRepository identityRepository;
    @Mock private UserRepository userRepository;
    @Mock private SocialProviderGate gate;
    @Mock private GoogleTokenVerifier googleTokenVerifier;
    @Mock private com.beautica.auth.social.apple.AppleSignInService appleSignInService;
    @Mock private ProviderRevocationQueue revocationQueue;
    @Mock private AuthReplayGuard replayGuard;
    @Mock private ReauthCheck reauthCheck;
    @Mock private SocialIdentityLinker identityLinker;
    @Mock private ContactChangeNotifier contactChangeNotifier;
    @Mock private AuthResponseBuilder authResponseBuilder;
    @Mock private RefreshTokenRepository refreshTokenRepository;
    @Mock private TokensValidAfterCache tokensValidAfterCache;
    @Mock private PlatformTransactionManager txManager;
    @Mock private ProviderEmailAdopter providerEmailAdopter;
    @Mock private com.beautica.user.security.CurrentPasswordCheck currentPasswordCheck;
    @Mock private User lockedUser;

    private IdentityService service;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-20T10:00:00.500Z"), ZoneOffset.UTC);
        service = new IdentityService(identityRepository, userRepository, gate, googleTokenVerifier,
                appleSignInService, revocationQueue, replayGuard,
                reauthCheck, identityLinker, contactChangeNotifier, authResponseBuilder, refreshTokenRepository,
                tokensValidAfterCache, clock, txManager, new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                providerEmailAdopter, currentPasswordCheck);
        when(providerEmailAdopter.adopt(any(), any(), any())).thenReturn(new ProviderEmailAdopter.Adoption(
                com.beautica.auth.social.dto.EmailOutcome.UNCHANGED, null));
        when(reauthCheck.verifyScoped(any(), any(), any(), any(), any())).thenReturn(ReauthCheck.Result.OK);
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(lockedUser));
        when(identityRepository.existsByUserIdAndProvider(USER_ID, SocialProvider.GOOGLE)).thenReturn(true);
    }

    private void preReadHash(String hash) {
        when(userRepository.findCurrentPasswordRow(USER_ID)).thenReturn(Optional.of(new CurrentPasswordRow(hash, true, null)));
    }

    private void lockedHash(String hash) {
        when(lockedUser.getPasswordHash()).thenReturn(hash);
        when(lockedUser.hasPassword()).thenReturn(hash != null);
    }

    private void googleTokenVerifies() {
        SocialProfile profile = mock(SocialProfile.class);
        when(googleTokenVerifier.verify("idt")).thenReturn(profile);
    }

    @Test
    @DisplayName("link: pre-read H1, locked user H2 -> 400 CURRENT_PASSWORD_INVALID, nothing linked, no notice")
    void should_refuseLink_when_passwordHashChangedUnderLock() {
        preReadHash(H1);
        lockedHash(H2);
        googleTokenVerifies();

        assertThatThrownBy(() -> service.linkGoogle(USER_ID, TOKEN_ISSUED_AT, new LinkIdentityRequest("idt", "pw", null)))
                .isInstanceOfSatisfying(VerificationException.class,
                        e -> assertThat(e.getCode()).isEqualTo(VerificationException.Code.CURRENT_PASSWORD_INVALID));

        verify(identityLinker, never()).link(any(UUID.class), any(SocialProfile.class), any(SocialSignInExtras.class));
        verifyNoInteractions(contactChangeNotifier);
    }

    @Test
    @DisplayName("unlink: pre-read H1, locked user H2 -> 400 CURRENT_PASSWORD_INVALID, nothing deleted, no notice")
    void should_refuseUnlink_when_passwordHashChangedUnderLock() {
        preReadHash(H1);
        lockedHash(H2);

        assertThatThrownBy(() -> service.unlink(USER_ID, TOKEN_ISSUED_AT, "GOOGLE", new UnlinkIdentityRequest("pw", null)))
                .isInstanceOfSatisfying(VerificationException.class,
                        e -> assertThat(e.getCode()).isEqualTo(VerificationException.Code.CURRENT_PASSWORD_INVALID));

        verify(identityRepository, never()).delete(any());
        verify(refreshTokenRepository, never()).deleteByUserId(any());
        verifyNoInteractions(contactChangeNotifier);
    }

    @Test
    @DisplayName("unlink: the password was removed under the lock (H1 -> none) -> 400 REAUTH_INVALID")
    void should_refuseUnlinkWithReauthInvalid_when_passwordGoneUnderLock() {
        preReadHash(H1);
        lockedHash(null);

        assertThatThrownBy(() -> service.unlink(USER_ID, TOKEN_ISSUED_AT, "GOOGLE", new UnlinkIdentityRequest("pw", null)))
                .isInstanceOfSatisfying(VerificationException.class,
                        e -> assertThat(e.getCode()).isEqualTo(VerificationException.Code.REAUTH_INVALID));

        verify(identityRepository, never()).delete(any());
    }

    @Test
    @DisplayName("link: pre-read H1 = locked H1 -> proceeds to the link and the notice")
    void should_link_when_passwordHashUnchanged() {
        preReadHash(H1);
        lockedHash(H1);
        googleTokenVerifies();
        when(replayGuard.firstUseIdToken(any(), any(), any())).thenReturn(true);
        UserIdentity identity = mock(UserIdentity.class);
        when(identityLinker.link(eq(USER_ID), any(SocialProfile.class), any(SocialSignInExtras.class))).thenReturn(identity);
        when(identity.getProvider()).thenReturn(SocialProvider.GOOGLE);
        when(identity.getEmail()).thenReturn("a@gmail.com");

        service.linkGoogle(USER_ID, TOKEN_ISSUED_AT, new LinkIdentityRequest("idt", "pw", null));

        verify(identityLinker).link(eq(USER_ID), any(SocialProfile.class), any(SocialSignInExtras.class));
        verify(contactChangeNotifier).identityLinked(lockedUser, SocialProvider.GOOGLE, "a@gmail.com");
    }

    @Test
    @DisplayName("B689 D16: the step-up is checked for the account, with the token issue time")
    void should_scopeLockoutKeyToAccountAndNetwork() {
        preReadHash(H1);
        lockedHash(H2);

        assertThatThrownBy(() -> service.unlink(USER_ID, TOKEN_ISSUED_AT, "GOOGLE", new UnlinkIdentityRequest("pw", null)))
                .isInstanceOf(VerificationException.class);

        verify(reauthCheck).verifyScoped(eq(USER_ID), eq(TOKEN_ISSUED_AT), eq(H1),
                eq("pw"), any());
    }
}
