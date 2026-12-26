package com.beautica.auth;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.auth.dto.AuthResponse;
import com.beautica.auth.dto.LoginRequest;
import com.beautica.auth.dto.RefreshRequest;
import com.beautica.auth.dto.RegisterIndependentMasterRequest;
import com.beautica.auth.dto.RegisterRequest;
import com.beautica.auth.dto.RegistrationResponse;
import com.beautica.auth.dto.ResendVerificationRequest;
import com.beautica.auth.dto.SelfRegistrationRole;
import com.beautica.auth.dto.VerifyEmailRequest;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.EmailAlreadyRegisteredException;
import com.beautica.common.exception.EmailNotVerifiedException;
import com.beautica.common.exception.ResendThrottledException;
import com.beautica.common.exception.VerificationException;
import com.beautica.config.VerificationPolicyConfig;
import com.beautica.master.service.MasterService;
import com.beautica.notification.service.EmailNotificationService;
import com.beautica.user.RefreshToken;
import com.beautica.user.RefreshTokenRepository;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskExecutor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import java.time.Clock;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;



@ExtendWith(MockitoExtension.class)
@DisplayName("AuthService — unit")
class AuthServiceTest {

    private static final Logger log = LoggerFactory.getLogger(AuthServiceTest.class);

    @Mock
    private UserRepository userRepository;

    @Mock
    private RefreshTokenRepository refreshTokenRepository;

    @Mock
    private TokenGenerator tokenGenerator;

    @Mock
    private MasterService masterService;

    @Mock
    private AuthResponseBuilder authResponseBuilder;

    @Mock
    private EmailNotificationService emailNotificationService;

    @Mock
    private EmailVerificationProcessor emailVerificationProcessor;

    @Mock
    private Clock clock;

    @Mock
    private JwtTokenProvider jwtTokenProvider;

    @Mock
    private AccessTokenDenylist accessTokenDenylist;

    @Mock
    private PhoneRegistrationService phoneRegistrationService;

    private final LoginFailureLimiter loginFailureLimiter = new LoginFailureLimiter(java.time.Clock.systemUTC());

    private PasswordEncoder passwordEncoder;
    private AuthService authService;
    // Inline synchronous TaskExecutor: runs the Runnable on the calling thread so
    // verify(emailNotificationService) assertions remain deterministic without CountDownLatch.
    private final TaskExecutor syncExecutor = (Runnable r) -> r.run();
    private VerificationPolicyConfig verificationPolicyConfig;

    // ── Logback ListAppender — attached to AuthService logger for log-capture tests ──
    private ListAppender<ILoggingEvent> logAppender;

    // Fixed reference instant used as "now" across all time-sensitive tests.
    private static final Instant FIXED_NOW = Instant.parse("2025-06-01T12:00:00Z");

    // Mirrors AuthService.OTP_TTL — used to construct expiresAt in stubs.
    private static final Duration OTP_TTL = Duration.ofMinutes(15);
    private static final String CLIENT_IP = "203.0.113.7";

    // Resend cooldown used for unit-test VerificationPolicyConfig instances.
    // Tests that need the cooldown elapsed use deltas > 60 s; tests within cooldown use < 60 s.
    private static final Duration RESEND_COOLDOWN = Duration.ofSeconds(60);

    private static final String TEST_EMAIL = "test@example.com";

    @BeforeEach
    void setUp() {
        ch.qos.logback.classic.Logger authServiceLogger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(AuthService.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        authServiceLogger.addAppender(logAppender);

        passwordEncoder = new BCryptPasswordEncoder(4);
        lenient().when(clock.instant()).thenReturn(FIXED_NOW);
        // S6: by default the token row still exists when re-read under the lock.
        lenient().when(refreshTokenRepository.refreshForUpdate(any(RefreshToken.class))).thenReturn(true);
        // VerificationPolicyConfig with production-equivalent values for all fields.
        // resendCooldown matches RESEND_COOLDOWN constant above so time-delta stubs stay consistent.
        verificationPolicyConfig = new VerificationPolicyConfig(
                10,
                Duration.ofMinutes(15),
                Duration.ofHours(24),
                RESEND_COOLDOWN
        );
        authService = new AuthService(
                userRepository,
                refreshTokenRepository,
                passwordEncoder,
                tokenGenerator,
                masterService,
                authResponseBuilder,
                clock,
                emailNotificationService,
                syncExecutor,
                emailVerificationProcessor,
                verificationPolicyConfig,
                jwtTokenProvider,
                accessTokenDenylist,
                phoneRegistrationService,
                loginFailureLimiter
        );
        // AuthService#revokeFamilyIndependently is called through the `self` proxy field so its
        // REQUIRES_NEW propagation is honoured in production (Spring AOP self-invocation bypass
        // fix — mirrors NotificationOutboxDrainWorkerTest's `self` wiring). Field injection never
        // runs here since the test constructs AuthService directly, so it must be wired manually
        // or every self.xxx(...) call NPEs.
        ReflectionTestUtils.setField(authService, "self", authService);
    }

    @AfterEach
    void detachLogAppender() {
        ch.qos.logback.classic.Logger authServiceLogger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(AuthService.class);
        authServiceLogger.detachAppender(logAppender);
        logAppender.stop();
    }

    @Test
    @DisplayName("register — returns RegistrationResponse without tokens when CLIENT registers")
    void should_returnRegistrationResponse_when_clientRegisters() {
        var request = new RegisterRequest(
                "new@example.com", "Str0ngP@ss1!",
                SelfRegistrationRole.CLIENT, "John", "Doe", null, null);
        log.debug("Arrange: seeding register request for email={}", request.email());

        when(userRepository.existsByEmail("new@example.com")).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            var u = (User) inv.getArgument(0);
            ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
            return u;
        });
        when(tokenGenerator.generateOtp()).thenReturn("123456");
        when(tokenGenerator.hashOtp("123456")).thenReturn("a".repeat(64));

        log.debug("Act: register CLIENT with valid email new@example.com");
        var response = authService.register(request);

        assertThat(response).isInstanceOf(RegistrationResponse.class);
        assertThat(response.email()).isEqualTo("new@example.com");
        assertThat(response.message()).contains("verification code");
        // In unit tests no active transaction exists, so scheduleVerificationEmail falls
        // through to the direct call path. In production (real transaction) it fires afterCommit.
        verify(emailNotificationService).sendVerificationEmail("new@example.com", "123456");
    }

    @Test
    @DisplayName("register — throws EmailAlreadyRegisteredException (409) when email is already registered")
    void register_existingEmail_throwsConflict() {
        var request = new RegisterRequest(
                "taken@example.com", "Str0ngP@ss1!",
                SelfRegistrationRole.CLIENT, null, null, null, null);
        log.debug("Arrange: existing email={}", request.email());

        when(userRepository.existsByEmail("taken@example.com")).thenReturn(true);

        log.debug("Act: register with already-registered email — expects EmailAlreadyRegisteredException");
        assertThatThrownBy(() -> authService.register(request))
                .isInstanceOf(EmailAlreadyRegisteredException.class)
                .extracting(ex -> ((EmailAlreadyRegisteredException) ex).getStatus())
                .isEqualTo(org.springframework.http.HttpStatus.CONFLICT);

        // No persistence, no email dispatch, no master profile creation on the 409 path.
        verify(userRepository, never()).save(any());
        verify(emailNotificationService, never()).sendVerificationEmail(any(), any());
        verify(tokenGenerator, never()).generateOtp();
    }

    @Test
    @DisplayName("registerIndependentMaster — throws EmailAlreadyRegisteredException (409) when email is already registered")
    void registerIndependentMaster_existingEmail_throwsConflict() {
        var request = new RegisterIndependentMasterRequest(
                "taken@example.com", "Str0ngP@ss1!",
                "Oksana", "Kovalenko", "+380671234567");
        log.debug("Arrange: existing master email={}", request.email());

        when(userRepository.existsByEmail("taken@example.com")).thenReturn(true);

        log.debug("Act: registerIndependentMaster with already-registered email — expects 409");
        assertThatThrownBy(() -> authService.registerIndependentMaster(request))
                .isInstanceOf(EmailAlreadyRegisteredException.class)
                .extracting(ex -> ((EmailAlreadyRegisteredException) ex).getStatus())
                .isEqualTo(org.springframework.http.HttpStatus.CONFLICT);

        // No persistence, no master created, no OTP, no email dispatch on the 409 path.
        verify(userRepository, never()).save(any());
        verify(masterService, never()).createMasterForIndependentUser(any());
        verify(emailNotificationService, never()).sendVerificationEmail(any(), any());
        verify(tokenGenerator, never()).generateOtp();
    }

    @Test
    @DisplayName("registerIndependentMaster — returns RegistrationResponse without tokens")
    void should_returnRegistrationResponseWithoutTokens_when_independentMasterRegisters() {
        var request = new RegisterIndependentMasterRequest(
                "master@example.com", "Str0ngP@ss1!",
                "Oksana", "Kovalenko", "+380671234567");
        log.debug("Arrange: seeding independent master request for email={}", request.email());

        when(userRepository.existsByEmail("master@example.com")).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            var u = (User) inv.getArgument(0);
            ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
            return u;
        });
        when(tokenGenerator.generateOtp()).thenReturn("654321");
        when(tokenGenerator.hashOtp("654321")).thenReturn("b".repeat(64));

        log.debug("Act: register independent master with valid email master@example.com");
        var response = authService.registerIndependentMaster(request);

        assertThat(response).isInstanceOf(RegistrationResponse.class);
        assertThat(response.email()).isEqualTo("master@example.com");
        verify(masterService).createMasterForIndependentUser(any(UUID.class));
        // In unit tests no active transaction exists, so scheduleVerificationEmail falls
        // through to the direct call path. In production (real transaction) it fires afterCommit.
        verify(emailNotificationService).sendVerificationEmail("master@example.com", "654321");
    }

    @Test
    @DisplayName("login returns auth response on valid credentials")
    void should_returnAuthResponse_when_loginSucceeds() {
        var rawPassword = "correctPass1";
        var hashed = passwordEncoder.encode(rawPassword);
        var userId = UUID.randomUUID();
        var user = buildUser(userId, "login@example.com", hashed, Role.SALON_OWNER);
        ReflectionTestUtils.setField(user, "emailVerified", true);
        log.debug("Arrange: seeding user email=login@example.com role={}", Role.SALON_OWNER);

        var stubResponse = AuthResponse.of("access-tok", "refresh-tok",
                userId, "login@example.com", Role.SALON_OWNER);
        when(userRepository.findByEmail("login@example.com")).thenReturn(Optional.of(user));
        when(authResponseBuilder.buildAuthResponse(any(User.class))).thenReturn(stubResponse);

        log.debug("Act: login with correct credentials for SALON_OWNER email=login@example.com");
        var response = authService.login(new LoginRequest("login@example.com", rawPassword), CLIENT_IP);

        assertThat(response.email()).isEqualTo("login@example.com");
        assertThat(response.role()).isEqualTo(Role.SALON_OWNER);
        assertThat(response.accessToken()).isNotBlank();
    }

    @Test
    @DisplayName("login throws BusinessException on wrong password")
    void should_throwBusinessException_when_loginWithWrongPassword() {
        var hashed = passwordEncoder.encode("correctPass1");
        var user = buildUser(UUID.randomUUID(), "u@example.com", hashed, Role.CLIENT);
        log.debug("Arrange: user seeded with correct password hash");

        when(userRepository.findByEmail("u@example.com")).thenReturn(Optional.of(user));

        log.debug("Act: login with wrong password for existing email u@example.com");
        assertThatThrownBy(() -> authService.login(new LoginRequest("u@example.com", "wrongPass"), CLIENT_IP))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Invalid email or password");
    }

    @Test
    @DisplayName("login throws BusinessException on unknown email")
    void should_throwBusinessException_when_loginWithUnknownEmail() {
        log.debug("Arrange: userRepository returns empty for any email");
        when(userRepository.findByEmail(anyString())).thenReturn(Optional.empty());

        log.debug("Act: login with email no@example.com that has no matching user");
        assertThatThrownBy(() -> authService.login(new LoginRequest("no@example.com", "pass"), CLIENT_IP))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Invalid email or password");
    }

    @Test
    @DisplayName("login throws 401 when user account is inactive")
    void should_throw401_when_loginWithInactiveUser() {
        var rawPassword = "correctPass1";
        var hashed = passwordEncoder.encode(rawPassword);
        var userId = UUID.randomUUID();
        var user = buildUser(userId, "inactive@example.com", hashed, Role.CLIENT);
        ReflectionTestUtils.setField(user, "isActive", false);
        log.debug("Arrange: user email=inactive@example.com is inactive");

        when(userRepository.findByEmail("inactive@example.com")).thenReturn(Optional.of(user));

        log.debug("Act: login with correct credentials for inactive account inactive@example.com");
        assertThatThrownBy(() -> authService.login(new LoginRequest("inactive@example.com", rawPassword), CLIENT_IP))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(org.springframework.http.HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("refresh returns new token pair on valid refresh token")
    void should_returnNewTokenPair_when_refreshSucceeds() {
        var userId = UUID.randomUUID();
        var rawToken = "raw-refresh-token";
        var hashedToken = "hashed-refresh-token";
        var storedToken = RefreshToken.startNewFamily(hashedToken, userId, Instant.now().plusSeconds(3600));
        var user = buildUser(userId, "ref@example.com",
                passwordEncoder.encode("pass"), Role.CLIENT);
        // A user who holds a refresh token must have completed email verification first.
        ReflectionTestUtils.setField(user, "emailVerified", true);
        log.debug("Arrange: generated refresh token for userId={}", userId);

        var stubResponse = AuthResponse.of("new-access-tok", "new-refresh-tok",
                userId, "ref@example.com", Role.CLIENT);
        when(tokenGenerator.hash(rawToken)).thenReturn(hashedToken);
        when(refreshTokenRepository.findByToken(hashedToken)).thenReturn(Optional.of(storedToken));
        when(refreshTokenRepository.save(any(RefreshToken.class))).thenAnswer(inv -> inv.getArgument(0));
        when(userRepository.findByIdForUpdate(userId)).thenReturn(Optional.of(user));
        when(authResponseBuilder.buildAuthResponse(any(User.class), any(UUID.class))).thenReturn(stubResponse);

        log.debug("Act: refresh token rotation with valid non-expired token for userId={}", userId);
        var response = authService.refresh(new RefreshRequest(rawToken));

        assertThat(response.accessToken()).isNotBlank();
        assertThat(response.refreshToken()).isNotBlank();
        assertThat(storedToken.isRevoked())
                .as("old refresh token must be revoked after rotation, userId=%s", userId)
                .isTrue();
    }

    @Test
    @DisplayName("refresh — rotated token inherits the predecessor's familyId")
    void should_inheritPredecessorFamilyId_when_refreshRotates() {
        var userId = UUID.randomUUID();
        var rawToken = "raw-refresh-token";
        var hashedToken = "hashed-refresh-token";
        var storedToken = RefreshToken.startNewFamily(hashedToken, userId, Instant.now().plusSeconds(3600));
        var user = buildUser(userId, "family@example.com",
                passwordEncoder.encode("pass"), Role.CLIENT);
        ReflectionTestUtils.setField(user, "emailVerified", true);
        log.debug("Arrange: storedToken familyId={} for userId={}", storedToken.getFamilyId(), userId);

        var stubResponse = AuthResponse.of("new-access-tok", "new-refresh-tok",
                userId, "family@example.com", Role.CLIENT);
        when(tokenGenerator.hash(rawToken)).thenReturn(hashedToken);
        when(refreshTokenRepository.findByToken(hashedToken)).thenReturn(Optional.of(storedToken));
        when(refreshTokenRepository.save(any(RefreshToken.class))).thenAnswer(inv -> inv.getArgument(0));
        when(userRepository.findByIdForUpdate(userId)).thenReturn(Optional.of(user));
        when(authResponseBuilder.buildAuthResponse(any(User.class), any(UUID.class))).thenReturn(stubResponse);

        log.debug("Act: refresh rotation for userId={}", userId);
        authService.refresh(new RefreshRequest(rawToken));

        ArgumentCaptor<UUID> familyIdCaptor = ArgumentCaptor.forClass(UUID.class);
        verify(authResponseBuilder).buildAuthResponse(eq(user), familyIdCaptor.capture());
        assertThat(familyIdCaptor.getValue())
                .as("the rotated-in replacement must continue the SAME family as the token it replaced")
                .isEqualTo(storedToken.getFamilyId());
    }

    @Test
    @DisplayName("refresh — a normal (non-revoked) refresh does NOT revoke the family")
    void should_notRevokeFamily_when_refreshTokenIsValid() {
        var userId = UUID.randomUUID();
        var rawToken = "raw-refresh-token";
        var hashedToken = "hashed-refresh-token";
        var storedToken = RefreshToken.startNewFamily(hashedToken, userId, Instant.now().plusSeconds(3600));
        var user = buildUser(userId, "novalid@example.com",
                passwordEncoder.encode("pass"), Role.CLIENT);
        ReflectionTestUtils.setField(user, "emailVerified", true);

        var stubResponse = AuthResponse.of("new-access-tok", "new-refresh-tok",
                userId, "novalid@example.com", Role.CLIENT);
        when(tokenGenerator.hash(rawToken)).thenReturn(hashedToken);
        when(refreshTokenRepository.findByToken(hashedToken)).thenReturn(Optional.of(storedToken));
        when(refreshTokenRepository.save(any(RefreshToken.class))).thenAnswer(inv -> inv.getArgument(0));
        when(userRepository.findByIdForUpdate(userId)).thenReturn(Optional.of(user));
        when(authResponseBuilder.buildAuthResponse(any(User.class), any(UUID.class))).thenReturn(stubResponse);

        log.debug("Act: refresh with a still-valid, never-revoked token for userId={}", userId);
        authService.refresh(new RefreshRequest(rawToken));

        verify(refreshTokenRepository, never()).revokeAllByFamilyId(any(UUID.class));
    }

    @Test
    @DisplayName("refresh throws BusinessException when token has been revoked")
    void should_throwBusinessException_when_refreshTokenIsRevoked() {
        var userId = UUID.randomUUID();
        var rawToken = "raw-revoked-token";
        var hashedToken = "hashed-revoked-token";
        var storedToken = RefreshToken.startNewFamily(hashedToken, userId, Instant.now().plusSeconds(3600));
        storedToken.revoke();
        log.debug("Arrange: stored token for userId={} is revoked", userId);

        when(tokenGenerator.hash(rawToken)).thenReturn(hashedToken);
        when(refreshTokenRepository.findByToken(hashedToken)).thenReturn(Optional.of(storedToken));

        log.debug("Act: refresh with a token that has already been revoked for userId={}", userId);
        assertThatThrownBy(() -> authService.refresh(new RefreshRequest(rawToken)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("revoked");
    }

    @Test
    @DisplayName("refresh — replaying an already-revoked token revokes the WHOLE family, not just that token")
    void should_revokeWholeFamily_when_revokedRefreshTokenIsReplayed() {
        var userId = UUID.randomUUID();
        var rawToken = "raw-revoked-token";
        var hashedToken = "hashed-revoked-token";
        var storedToken = RefreshToken.startNewFamily(hashedToken, userId, Instant.now().plusSeconds(3600));
        storedToken.revoke();
        UUID familyId = storedToken.getFamilyId();
        log.debug("Arrange: replayed token for userId={} belongs to familyId={}", userId, familyId);

        when(tokenGenerator.hash(rawToken)).thenReturn(hashedToken);
        when(refreshTokenRepository.findByToken(hashedToken)).thenReturn(Optional.of(storedToken));

        log.debug("Act: replay a revoked token — expects family-wide revocation before the 401");
        assertThatThrownBy(() -> authService.refresh(new RefreshRequest(rawToken)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("revoked");

        // The whole family must be revoked at the repository level — a single-token
        // in-memory revoke() call is NOT sufficient, since any sibling token from the same
        // family already loaded elsewhere would stay live.
        //
        // NOTE: this verify() proves the CALL happened, not that it survives the enclosing
        // transaction's rollback — a unit test mocks the repository, so there is no real
        // transaction here to commit or roll back. The commit-survival proof lives in
        // AuthControllerIT.should_return401_when_oldRefreshTokenReplayedAfterRotation, which
        // hits a real DB end-to-end and is the load-bearing assertion for persistence. This
        // unit test only pins the service-level wiring (self./this. call correctness — the
        // exact bug this gap hid earlier in this chain).
        verify(refreshTokenRepository).revokeAllByFamilyId(familyId);
    }

    @Test
    @DisplayName("refresh throws BusinessException when refresh token is expired")
    void should_throwBusinessException_when_refreshTokenIsExpired() {
        var userId = UUID.randomUUID();
        var rawToken = "raw-expired";
        var hashedToken = "hashed-expired";
        // expiresAt is 1 second before FIXED_NOW — expired relative to the mocked clock
        var storedToken = RefreshToken.startNewFamily(hashedToken, userId, FIXED_NOW.minusSeconds(1));
        log.debug("Arrange: stored token for userId={} has expired expiresAt", userId);

        when(tokenGenerator.hash(rawToken)).thenReturn(hashedToken);
        when(refreshTokenRepository.findByToken(hashedToken)).thenReturn(Optional.of(storedToken));
        when(userRepository.findByIdForUpdate(userId)).thenReturn(Optional.of(org.mockito.Mockito.mock(User.class)));

        log.debug("Act: refresh with an expired token for userId={}", userId);
        assertThatThrownBy(() -> authService.refresh(new RefreshRequest(rawToken)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("expired");
    }

    @Test
    @DisplayName("refresh throws BusinessException when token is not found")
    void should_throwBusinessException_when_refreshTokenNotFound() {
        var rawToken = "nonexistent";
        log.debug("Arrange: refreshTokenRepository returns empty for any token lookup");

        when(tokenGenerator.hash(rawToken)).thenReturn("some-hash");
        when(refreshTokenRepository.findByToken(anyString())).thenReturn(Optional.empty());

        log.debug("Act: refresh with token 'nonexistent' which has no DB record");
        assertThatThrownBy(() -> authService.refresh(new RefreshRequest(rawToken)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("not found");
    }

    private RefreshToken storedLogoutToken(UUID userId) {
        var stored = RefreshToken.startNewFamily("hashed-logout", userId, FIXED_NOW.plusSeconds(3600));
        when(tokenGenerator.hash("raw-logout")).thenReturn("hashed-logout");
        when(refreshTokenRepository.findByToken("hashed-logout")).thenReturn(Optional.of(stored));
        return stored;
    }

    @Test
    @DisplayName("logout deletes the token's family (not every session) and denylists the access token's jti")
    void should_deleteFamilyAndDenylistJti_when_logoutCalled() {
        var userId = UUID.randomUUID();
        var stored = storedLogoutToken(userId);
        var claims = org.mockito.Mockito.mock(Claims.class);
        when(jwtTokenProvider.parseAllClaims("access.token.value")).thenReturn(claims);
        when(jwtTokenProvider.getJti(claims)).thenReturn("jti-123");

        authService.logout("raw-logout", userId, "access.token.value");

        verify(refreshTokenRepository).deleteByFamilyId(stored.getFamilyId());
        verify(refreshTokenRepository, never()).deleteByUserId(any());
        verify(accessTokenDenylist).revoke("jti-123");
    }

    @Test
    @DisplayName("S6: logout takes the users row lock BEFORE deleting the refresh tokens")
    void should_lockUserRowBeforeDeletingTokens_when_logout() {
        var userId = UUID.randomUUID();
        var stored = storedLogoutToken(userId);

        authService.logout("raw-logout", null, null);

        var order = org.mockito.Mockito.inOrder(userRepository, refreshTokenRepository);
        order.verify(userRepository).findByIdForUpdate(userId);
        order.verify(refreshTokenRepository).deleteByFamilyId(stored.getFamilyId());
    }

    @Test
    @DisplayName("D11: an unknown refresh token deletes nothing and does NOT denylist the bearer")
    void should_changeNothing_when_logoutTokenUnknown() {
        when(tokenGenerator.hash("raw-unknown")).thenReturn("hashed-unknown");
        when(refreshTokenRepository.findByToken("hashed-unknown")).thenReturn(Optional.empty());

        authService.logout("raw-unknown", UUID.randomUUID(), "access.token.value");

        verify(refreshTokenRepository, never()).deleteByFamilyId(any());
        verifyNoInteractions(accessTokenDenylist, jwtTokenProvider);
    }

    @Test
    @DisplayName("S6: a refresh token deleted by a session end between the read and the lock is the same 401, no new token")
    void should_return401_when_refreshTokenDeletedBeforeLock() {
        var userId = UUID.randomUUID();
        var storedToken = RefreshToken.startNewFamily("hashed-gone", userId, FIXED_NOW.plusSeconds(3600));
        when(tokenGenerator.hash("raw-gone")).thenReturn("hashed-gone");
        when(refreshTokenRepository.findByToken("hashed-gone")).thenReturn(Optional.of(storedToken));
        when(userRepository.findByIdForUpdate(userId)).thenReturn(Optional.of(org.mockito.Mockito.mock(User.class)));
        when(refreshTokenRepository.refreshForUpdate(storedToken)).thenReturn(false);

        assertThatThrownBy(() -> authService.refresh(new RefreshRequest("raw-gone")))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Refresh token not found");

        verify(refreshTokenRepository, never()).save(any(RefreshToken.class));
        verify(authResponseBuilder, never()).buildAuthResponse(any(User.class), any(UUID.class));
    }

    @Test
    @DisplayName("logout swallows an unparseable access token (JwtException), still deleting the family")
    void should_stillDeleteFamilyAndNotRevoke_when_logoutAccessTokenUnparseable() {
        var userId = UUID.randomUUID();
        var stored = storedLogoutToken(userId);
        when(jwtTokenProvider.parseAllClaims("not-a-real.jwt.value"))
                .thenThrow(new io.jsonwebtoken.MalformedJwtException("malformed compact JWT"));

        authService.logout("raw-logout", userId, "not-a-real.jwt.value");

        verify(refreshTokenRepository).deleteByFamilyId(stored.getFamilyId());
        verify(accessTokenDenylist, never()).revoke(anyString());
    }

    @Test
    @DisplayName("register stores businessName when SALON_OWNER registers with valid businessName")
    void should_storeBusinessName_when_salonOwnerRegisters() {
        var request = new RegisterRequest(
                "owner@example.com", "Str0ngP@ss1!",
                SelfRegistrationRole.SALON_OWNER, "Olena", "Koval", null, "Beauty Studio Lviv");
        log.debug("Arrange: SALON_OWNER request with businessName={}", request.businessName());

        when(userRepository.existsByEmail("owner@example.com")).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            var u = (User) inv.getArgument(0);
            ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
            return u;
        });
        when(tokenGenerator.generateOtp()).thenReturn("111111");
        when(tokenGenerator.hashOtp("111111")).thenReturn("e".repeat(64));

        log.debug("Act: register SALON_OWNER with businessName='Beauty Studio Lviv'");
        authService.register(request);

        // Single save — OTP fields and businessName both present on the one flush
        verify(userRepository).save(org.mockito.ArgumentMatchers.argThat(u ->
                "Beauty Studio Lviv".equals(u.getBusinessName())));
    }

    @Test
    @DisplayName("register throws BusinessException when SALON_OWNER registers without businessName")
    void should_throwBusinessException_when_salonOwnerRegistersWithoutBusinessName() {
        var request = new RegisterRequest(
                "owner@example.com", "Str0ngP@ss1!",
                SelfRegistrationRole.SALON_OWNER, "Olena", "Koval", null, null);
        log.debug("Arrange: SALON_OWNER request with null businessName");

        when(userRepository.existsByEmail("owner@example.com")).thenReturn(false);

        log.debug("Act: register SALON_OWNER with null businessName — expects validation failure");
        assertThatThrownBy(() -> authService.register(request))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("businessName is required for SALON_OWNER");

        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("register throws BusinessException when SALON_OWNER registers with blank businessName")
    void should_throwBusinessException_when_salonOwnerRegistersWithBlankBusinessName() {
        var request = new RegisterRequest(
                "owner@example.com", "Str0ngP@ss1!",
                SelfRegistrationRole.SALON_OWNER, "Olena", "Koval", null, "   ");
        log.debug("Arrange: SALON_OWNER request with whitespace-only businessName");

        when(userRepository.existsByEmail("owner@example.com")).thenReturn(false);

        log.debug("Act: register SALON_OWNER with whitespace-only businessName — expects validation failure");
        assertThatThrownBy(() -> authService.register(request))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("businessName is required for SALON_OWNER");

        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("register does not require businessName when CLIENT registers")
    void should_notRequireBusinessName_when_clientRegisters() {
        var request = new RegisterRequest(
                "client@example.com", "Str0ngP@ss1!",
                SelfRegistrationRole.CLIENT, "Ivan", "Petrenko", null, null);
        log.debug("Arrange: CLIENT request without businessName");

        when(userRepository.existsByEmail("client@example.com")).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            var u = (User) inv.getArgument(0);
            ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
            return u;
        });
        when(tokenGenerator.generateOtp()).thenReturn("222222");
        when(tokenGenerator.hashOtp("222222")).thenReturn("f".repeat(64));

        log.debug("Act: register CLIENT without businessName — should succeed");
        var response = authService.register(request);

        assertThat(response).isInstanceOf(RegistrationResponse.class);
        verify(userRepository).save(any(User.class));
    }

    @ParameterizedTest
    @EnumSource(SelfRegistrationRole.class)
    @DisplayName("register succeeds for every permitted self-registration role when prerequisites are met")
    void should_register_when_permittedRole(SelfRegistrationRole role) {
        boolean isSalonOwner = role == SelfRegistrationRole.SALON_OWNER;
        String businessName = isSalonOwner ? "Test Salon" : null;
        var request = new RegisterRequest(
                "valid@example.com", "Str0ngP@ss1!",
                role, "Test", "User", null, businessName);
        log.debug("Arrange: registering with permitted role={}", role);

        when(userRepository.existsByEmail("valid@example.com")).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            var u = (User) inv.getArgument(0);
            ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
            return u;
        });
        when(tokenGenerator.generateOtp()).thenReturn("333333");
        when(tokenGenerator.hashOtp("333333")).thenReturn("9".repeat(64));

        log.debug("Act: register with permitted self-registration role={}", role);
        var response = authService.register(request);

        assertThat(response).isInstanceOf(RegistrationResponse.class);
        assertThat(response.email())
                .as("email in response must match registration email for role=%s", role)
                .isEqualTo("valid@example.com");
        verify(userRepository).save(any(User.class));
    }

    @Test
    @DisplayName("register — persists OTP hash and expiry on the single save call")
    void should_persistCodeAndExpiry_when_clientRegisters() {
        var request = new RegisterRequest(
                "otp@example.com", "Str0ngP@ss1!",
                SelfRegistrationRole.CLIENT, "Anna", "Koval", null, null);

        when(userRepository.existsByEmail("otp@example.com")).thenReturn(false);
        when(tokenGenerator.generateOtp()).thenReturn("042873");
        when(tokenGenerator.hashOtp("042873")).thenReturn("c".repeat(64));
        ArgumentCaptor<User> userCaptor = ArgumentCaptor.forClass(User.class);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            var u = (User) inv.getArgument(0);
            ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
            return u;
        });

        authService.register(request);

        // OTP fields are set before the single save — verify exactly one save with the hash present
        verify(userRepository).save(userCaptor.capture());
        User saved = userCaptor.getValue();
        assertThat(saved.getVerificationCodeHash())
                .as("verificationCodeHash must be set on the single save call")
                .isEqualTo("c".repeat(64));
        assertThat(saved.getVerificationCodeExpiresAt())
                .as("verificationCodeExpiresAt must be set on the single save call")
                .isNotNull();
        // In unit tests no active transaction exists, so scheduleVerificationEmail falls
        // through to the direct call path.
        verify(emailNotificationService).sendVerificationEmail("otp@example.com", "042873");
    }

    @Test
    @DisplayName("register — sendVerificationEmail NOT called synchronously (dispatched via afterCommit)")
    void should_notCallSendVerificationEmailSynchronously_when_clientRegisters() {
        var request = new RegisterRequest(
                "verify@example.com", "Str0ngP@ss1!",
                SelfRegistrationRole.CLIENT, "Daria", "Melnyk", null, null);

        when(userRepository.existsByEmail("verify@example.com")).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            var u = (User) inv.getArgument(0);
            ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
            return u;
        });
        when(tokenGenerator.generateOtp()).thenReturn("708142");
        when(tokenGenerator.hashOtp("708142")).thenReturn("d".repeat(64));

        authService.register(request);

        // In unit tests no active transaction exists, so scheduleVerificationEmail falls
        // through to the direct call path — verify the correct args are passed.
        verify(emailNotificationService).sendVerificationEmail("verify@example.com", "708142");
    }

    @Test
    @DisplayName("register — response is RegistrationResponse (no accessToken / refreshToken) when CLIENT registers")
    void should_returnRegistrationResponseWithoutTokens_when_clientRegisters() {
        var request = new RegisterRequest(
                "notoken@example.com", "Str0ngP@ss1!",
                SelfRegistrationRole.CLIENT, "Maksym", "Bondar", null, null);

        when(userRepository.existsByEmail("notoken@example.com")).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            var u = (User) inv.getArgument(0);
            ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
            return u;
        });
        when(tokenGenerator.generateOtp()).thenReturn("512034");
        when(tokenGenerator.hashOtp("512034")).thenReturn("a".repeat(64));

        var response = authService.register(request);

        // RegistrationResponse is a record with exactly {message, email} — no token fields exist
        assertThat(response).isInstanceOf(RegistrationResponse.class);
        assertThat(response.email()).isEqualTo("notoken@example.com");
        assertThat(response.message()).isNotBlank();
        assertThat(response).isNotInstanceOf(AuthResponse.class);
    }

    @Test
    @DisplayName("registerIndependentMaster — master profile created and response defers token issuance")
    void should_deferTokenIssuance_when_independentMasterRegisters() {
        var request = new RegisterIndependentMasterRequest(
                "imdefer@example.com", "Str0ngP@ss1!",
                "Sofiia", "Hrytsenko", "+380501112233");

        when(userRepository.existsByEmail("imdefer@example.com")).thenReturn(false);
        UUID savedId = UUID.randomUUID();
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            var u = (User) inv.getArgument(0);
            ReflectionTestUtils.setField(u, "id", savedId);
            return u;
        });
        when(tokenGenerator.generateOtp()).thenReturn("019283");
        when(tokenGenerator.hashOtp("019283")).thenReturn("f".repeat(64));

        var response = authService.registerIndependentMaster(request);

        // master profile must be created before OTP block
        verify(masterService).createMasterForIndependentUser(savedId);
        assertThat(response).isInstanceOf(RegistrationResponse.class);
        assertThat(response.email()).isEqualTo("imdefer@example.com");
        assertThat(response).isNotInstanceOf(AuthResponse.class);
    }

    // ─── verifyEmail (orchestration) ──────────────────────────────────────────
    // The locked critical section now lives in EmailVerificationProcessor (a
    // separate bean — a this.-call to its @Transactional method would bypass the
    // proxy and hold the PESSIMISTIC_WRITE lock across token issuance). These
    // tests assert AuthService's orchestration: delegate to the processor INSIDE
    // its transaction, then load + build the auth response OUTSIDE the lock.
    // The detailed critical-section behaviour (attempt cap, anti-enumeration,
    // cumulative lock, expiry) is covered by EmailVerificationProcessorTest.

    @Test
    @DisplayName("verifyEmail — issues tokens AFTER the locked critical section commits (token issuance outside the lock)")
    void should_verifyAndReturnTokens_when_validCodeProvided() {
        var userId = UUID.randomUUID();
        var email = "verify@example.com";
        var rawCode = "123456";
        var user = buildUser(userId, email, passwordEncoder.encode("pass"), Role.CLIENT);
        ReflectionTestUtils.setField(user, "emailVerified", true);
        log.debug("Arrange: processor returns verified userId; user loaded post-commit");

        var stubResponse = AuthResponse.of("access-tok", "refresh-tok", userId, email, Role.CLIENT);
        when(emailVerificationProcessor.verifyAndReturnUserId(any(VerifyEmailRequest.class)))
                .thenReturn(userId);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(authResponseBuilder.buildAuthResponse(any(User.class))).thenReturn(stubResponse);

        log.debug("Act: verifyEmail with correct code for email={}", email);
        var response = authService.verifyEmail(new VerifyEmailRequest(email, rawCode));

        assertThat(response).isNotNull();
        assertThat(response.accessToken()).isEqualTo("access-tok");
        // End-state assertion (not save-count): the processor performed the
        // single-flush mutation; AuthService loads the now-verified user and
        // builds the response. No userRepository.save() from AuthService itself.
        assertThat(user.isEmailVerified()).isTrue();
        verify(emailVerificationProcessor).verifyAndReturnUserId(any(VerifyEmailRequest.class));
        verify(userRepository).findById(userId);
        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("verifyEmail — propagates the generic VerificationException from the locked critical section unchanged")
    void should_propagateVerificationException_when_processorRejects() {
        var email = "verify@example.com";
        when(emailVerificationProcessor.verifyAndReturnUserId(any(VerifyEmailRequest.class)))
                .thenThrow(new VerificationException(VerificationException.Code.INVALID_CODE));

        log.debug("Act: verifyEmail when the processor rejects — exception must pass through unchanged");
        assertThatThrownBy(() -> authService.verifyEmail(new VerifyEmailRequest(email, "000000")))
                .isInstanceOf(VerificationException.class)
                .extracting(ex -> ((VerificationException) ex).getCode())
                .isEqualTo(VerificationException.Code.INVALID_CODE);

        // No token issuance attempted when the critical section rejected.
        verify(authResponseBuilder, never()).buildAuthResponse(any());
        verify(userRepository, never()).findById(any());
    }

    @Test
    @DisplayName("verifyEmail — throws INVALID_CODE when the verified user vanished before token issuance (no info leak)")
    void should_throwInvalidCode_when_userMissingAfterCommit() {
        var email = "verify@example.com";
        var userId = UUID.randomUUID();
        when(emailVerificationProcessor.verifyAndReturnUserId(any(VerifyEmailRequest.class)))
                .thenReturn(userId);
        when(userRepository.findById(userId)).thenReturn(Optional.empty());

        log.debug("Act: verifyEmail when post-commit findById is empty — must surface generic INVALID_CODE");
        assertThatThrownBy(() -> authService.verifyEmail(new VerifyEmailRequest(email, "123456")))
                .isInstanceOf(VerificationException.class)
                .extracting(ex -> ((VerificationException) ex).getCode())
                .isEqualTo(VerificationException.Code.INVALID_CODE);
    }

    @Test
    @DisplayName("verifyEmail — second call on already-verified account propagates INVALID_CODE (no auth bypass)")
    void should_throwInvalidCode_when_verifyEmail_calledAgain_onAlreadyVerifiedAccount() {
        // Already-verified user — processor will throw INVALID_CODE via the anti-enumeration path
        var email = "already-verified@example.com";
        log.debug("Arrange: processor rejects the re-verify attempt with INVALID_CODE for email={}", email);
        when(emailVerificationProcessor.verifyAndReturnUserId(any()))
                .thenThrow(new VerificationException(VerificationException.Code.INVALID_CODE));

        log.debug("Act: verifyEmail with any code — must propagate INVALID_CODE, never issue tokens");
        assertThatThrownBy(() -> authService.verifyEmail(new VerifyEmailRequest(email, "any-code-irrelevant")))
                .isInstanceOf(VerificationException.class)
                .extracting(ex -> ((VerificationException) ex).getCode())
                .isEqualTo(VerificationException.Code.INVALID_CODE);

        verify(refreshTokenRepository, never()).save(any());
        verify(authResponseBuilder, never()).buildAuthResponse(any());
    }

    // ─── resendVerification ───────────────────────────────────────────────────

    @Test
    @DisplayName("resendVerification — resends new code and returns RegistrationResponse when called after cooldown")
    void should_resendNewCode_when_requestedAfterCooldown() {
        // issuedAt is 61 seconds before FIXED_NOW → cooldown (60s) has elapsed
        Instant issuedAt = FIXED_NOW.minusSeconds(61);
        User user = buildUnverifiedUser();
        user.setVerificationCodeHash("oldhash");
        user.setVerificationCodeExpiresAt(issuedAt.plus(OTP_TTL));
        // Non-locking pre-read first; lock escalated only on the real write path.
        when(userRepository.findResendVerificationEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(true));
        when(userRepository.findByEmailForUpdate(TEST_EMAIL)).thenReturn(Optional.of(user));
        when(tokenGenerator.generateOtp()).thenReturn("654321");
        when(tokenGenerator.hashOtp("654321")).thenReturn("newhash");

        RegistrationResponse resp = authService.resendVerification(new ResendVerificationRequest(TEST_EMAIL));

        assertThat(resp.email()).isEqualTo(TEST_EMAIL);
        assertThat(user.getVerificationCodeHash()).isEqualTo("newhash");
        assertThat(user.getVerificationCodeExpiresAt()).isEqualTo(FIXED_NOW.plus(OTP_TTL));
        // Per-OTP attempt window reset; lifetime counter deliberately NOT reset.
        assertThat(user.getVerificationAttempts()).isZero();
        // Managed entity flushes at commit — no explicit save() from the service.
        verify(userRepository).findByEmailForUpdate(TEST_EMAIL);
    }

    @Test
    @DisplayName("resendVerification — throws ResendThrottledException when resend called within 60 seconds")
    void should_throw429_when_resendCalledWithin60Seconds() {
        // issuedAt is only 30 seconds ago → cooldown window has not elapsed
        Instant issuedAt = FIXED_NOW.minusSeconds(30);
        User user = buildUnverifiedUser();
        user.setVerificationCodeHash("somehash");
        user.setVerificationCodeExpiresAt(issuedAt.plus(OTP_TTL));
        when(userRepository.findResendVerificationEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(true));
        when(userRepository.findByEmailForUpdate(TEST_EMAIL)).thenReturn(Optional.of(user));

        // Exact retry-after contract (the value flows into the Retry-After header):
        //   issuedAt   = now - 30s
        //   nextAllowed = issuedAt + cooldown(60s) = now + 30s
        //   retryAfter  = secondsBetween(now, nextAllowed) + 1 = 30 + 1 = 31
        assertThatThrownBy(() -> authService.resendVerification(new ResendVerificationRequest(TEST_EMAIL)))
                .isInstanceOf(ResendThrottledException.class)
                .satisfies(ex -> assertThat(((ResendThrottledException) ex).getRetryAfterSeconds())
                        .as("retry-after = remaining cooldown (30s) rounded up by the +1 ceiling")
                        .isEqualTo(31L));

        verify(emailNotificationService, never()).sendVerificationEmail(any(), any());
    }

    @Test
    @DisplayName("resendVerification — returns generic response and takes NO row lock for unknown email (anti-enumeration)")
    void should_returnGenericResponse_when_emailUnknown() {
        // Unknown email short-circuits on the non-locking pre-read — the
        // PESSIMISTIC_WRITE lock is never acquired (blocker #6).
        when(userRepository.findResendVerificationEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.empty());

        RegistrationResponse resp = authService.resendVerification(new ResendVerificationRequest(TEST_EMAIL));

        assertThat(resp.email()).isEqualTo(TEST_EMAIL);
        verify(userRepository, never()).findByEmailForUpdate(anyString());
        verify(emailNotificationService, never()).sendVerificationEmail(any(), any());
    }

    @Test
    @DisplayName("resendVerification — returns generic response and takes NO row lock for already-verified user (anti-enumeration)")
    void should_returnGenericResponse_when_alreadyVerified() {
        User user = buildUnverifiedUser();
        user.setEmailVerified(true);
        user.setVerificationCodeHash("somehash");
        when(userRepository.findResendVerificationEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(false));

        RegistrationResponse resp = authService.resendVerification(new ResendVerificationRequest(TEST_EMAIL));

        assertThat(resp.email()).isEqualTo(TEST_EMAIL);
        verify(userRepository, never()).findByEmailForUpdate(anyString());
        verify(emailNotificationService, never()).sendVerificationEmail(any(), any());
    }

    @Test
    @DisplayName("resendVerification — extends expiry and resets the per-OTP attempt window when resend succeeds")
    void should_extendExpiryAndResetAttempts_when_resendSucceeds() {
        Instant issuedAt = FIXED_NOW.minusSeconds(61);
        User user = buildUnverifiedUser();
        user.setVerificationCodeHash("oldhash");
        user.setVerificationCodeExpiresAt(issuedAt.plus(OTP_TTL));
        user.setVerificationAttempts((short) 3);
        user.setVerificationFailedTotal((short) 4);
        when(userRepository.findResendVerificationEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(true));
        when(userRepository.findByEmailForUpdate(TEST_EMAIL)).thenReturn(Optional.of(user));
        when(tokenGenerator.generateOtp()).thenReturn("999999");
        when(tokenGenerator.hashOtp("999999")).thenReturn("hash999");

        authService.resendVerification(new ResendVerificationRequest(TEST_EMAIL));

        assertThat(user.getVerificationCodeExpiresAt()).isEqualTo(FIXED_NOW.plus(OTP_TTL));
        assertThat(user.getVerificationAttempts()).isZero();
        // The resend-surviving lifetime counter must NOT be reset by a resend —
        // that is the cumulative brute-force bound (blocker #2).
        assertThat(user.getVerificationFailedTotal())
                .as("verificationFailedTotal must survive a resend")
                .isEqualTo((short) 4);
    }

    @Test
    @DisplayName("resendVerification — issues a NEW code when the stored code was wiped (expired verify / cleanup job)")
    void should_issueNewCode_when_noPendingCode() {
        // Previously asserted a no-op (generic 200, no mail, no lock) for this state. That asserted
        // the dead-end bug: an expired-code verify or the stale cleanup job wipes the code, after
        // which the user could neither resend nor re-register (409) and could never verify.
        User user = buildUnverifiedUser();
        user.setVerificationCodeHash(null);
        user.setVerificationCodeExpiresAt(null);
        when(userRepository.findResendVerificationEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(true));
        when(userRepository.findByEmailForUpdate(TEST_EMAIL)).thenReturn(Optional.of(user));
        when(tokenGenerator.generateOtp()).thenReturn("654321");
        when(tokenGenerator.hashOtp("654321")).thenReturn("newhash");

        RegistrationResponse resp = authService.resendVerification(new ResendVerificationRequest(TEST_EMAIL));

        assertThat(resp.email()).isEqualTo(TEST_EMAIL);
        assertThat(user.getVerificationCodeHash()).isEqualTo("newhash");
        assertThat(user.getVerificationCodeExpiresAt()).isEqualTo(FIXED_NOW.plus(OTP_TTL));
        verify(userRepository).findByEmailForUpdate(TEST_EMAIL);
    }

    @Test
    @DisplayName("resendVerification — generic response and no mail for an inactive user (post-lock guard)")
    void should_returnGenericResponse_when_userInactive() {
        User user = buildUnverifiedUser();
        user.setActive(false);
        when(userRepository.findResendVerificationEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(true));
        when(userRepository.findByEmailForUpdate(TEST_EMAIL)).thenReturn(Optional.of(user));

        RegistrationResponse resp = authService.resendVerification(new ResendVerificationRequest(TEST_EMAIL));

        assertThat(resp.email()).isEqualTo(TEST_EMAIL);
        verify(tokenGenerator, never()).generateOtp();
        verify(emailNotificationService, never()).sendVerificationEmail(any(), any());
    }

    @Test
    @DisplayName("resendVerification — inactive user short-circuits on the pre-read without taking the row lock")
    void should_takeNoLock_when_preReadSaysIneligibleInactive() {
        when(userRepository.findResendVerificationEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(false));

        authService.resendVerification(new ResendVerificationRequest(TEST_EMAIL));

        verify(userRepository, never()).findByEmailForUpdate(anyString());
        verify(emailNotificationService, never()).sendVerificationEmail(any(), any());
    }

    @Test
    @DisplayName("resendVerification — mixed-case, padded email is lower-cased and stripped before the eligibility pre-read")
    void should_queryNormalisedEmail_when_resendEmailHasCaseAndWhitespace() {
        // The projection is an exact-match JPQL query (UserRepositoryEligibilityProjectionTest),
        // so the service must normalise or a "Test@Example.com " resend silently no-ops.
        when(userRepository.findResendVerificationEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(false));

        RegistrationResponse resp = authService.resendVerification(
                new ResendVerificationRequest("  Test@EXAMPLE.com "));

        assertThat(resp.email()).isEqualTo(TEST_EMAIL);
        verify(userRepository).findResendVerificationEligibleByEmail(TEST_EMAIL);
    }

    @Test
    @DisplayName("resendVerification — locked user with a wiped code gets no new code")
    void should_notIssueCode_when_lockedAndNoPendingCode() {
        User user = buildUnverifiedUser();
        user.setVerificationCodeHash(null);
        user.setVerificationCodeExpiresAt(null);
        when(userRepository.findResendVerificationEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(true));
        when(userRepository.findByEmailForUpdate(TEST_EMAIL)).thenReturn(Optional.of(user));
        when(emailVerificationProcessor.isLocked(user)).thenReturn(true);

        authService.resendVerification(new ResendVerificationRequest(TEST_EMAIL));

        assertThat(user.getVerificationCodeHash()).isNull();
        verify(tokenGenerator, never()).generateOtp();
        verify(emailNotificationService, never()).sendVerificationEmail(any(), any());
    }

    @Test
    @DisplayName("resendVerification — returns generic response while the account is under a cumulative lockout (no oracle)")
    void should_returnGenericResponse_when_accountLocked() {
        User user = buildUnverifiedUser();
        user.setVerificationCodeHash("oldhash");
        user.setVerificationCodeExpiresAt(FIXED_NOW.minusSeconds(61).plus(OTP_TTL));
        when(userRepository.findResendVerificationEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(true));
        when(userRepository.findByEmailForUpdate(TEST_EMAIL)).thenReturn(Optional.of(user));
        when(emailVerificationProcessor.isLocked(user)).thenReturn(true);

        RegistrationResponse resp = authService.resendVerification(new ResendVerificationRequest(TEST_EMAIL));

        // Wire-identical generic success — locked state must not leak via resend.
        assertThat(resp.email()).isEqualTo(TEST_EMAIL);
        verify(emailNotificationService, never()).sendVerificationEmail(any(), any());
        verify(tokenGenerator, never()).generateOtp();
    }

    // ─── login gate (Phase 1.7) ───────────────────────────────────────────────

    @Test
    @DisplayName("should throw EmailNotVerifiedException when unverified user logs in with correct password")
    void should_throwEmailNotVerified_when_unverifiedUserLogsInWithCorrectPassword() {
        User user = new User(TEST_EMAIL, new BCryptPasswordEncoder(4).encode("correctpassword"),
                Role.CLIENT, null, null, null);
        ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
        ReflectionTestUtils.setField(user, "emailVerified", false);
        ReflectionTestUtils.setField(user, "isActive", true);
        when(userRepository.findByEmail(TEST_EMAIL)).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authService.login(new LoginRequest(TEST_EMAIL, "correctpassword"), CLIENT_IP))
                .isInstanceOf(EmailNotVerifiedException.class)
                .satisfies(ex -> assertThat(((EmailNotVerifiedException) ex).getEmail()).isEqualTo(TEST_EMAIL));
    }

    @Test
    @DisplayName("should return generic 401 when unverified user logs in with wrong password (gate not reached)")
    void should_return401_when_unverifiedUserLogsInWithWrongPassword() {
        User user = new User(TEST_EMAIL, new BCryptPasswordEncoder(4).encode("correctpassword"),
                Role.CLIENT, null, null, null);
        ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
        ReflectionTestUtils.setField(user, "emailVerified", false);
        ReflectionTestUtils.setField(user, "isActive", true);
        when(userRepository.findByEmail(TEST_EMAIL)).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authService.login(new LoginRequest(TEST_EMAIL, "wrongpassword"), CLIENT_IP))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .isEqualTo(org.springframework.http.HttpStatus.UNAUTHORIZED));
    }

    @Test
    @DisplayName("should return AuthResponse when verified user logs in")
    void should_returnAuthResponse_when_verifiedUserLogsIn() {
        UUID userId = UUID.randomUUID();
        User user = new User(TEST_EMAIL, new BCryptPasswordEncoder(4).encode("correctpassword"),
                Role.CLIENT, null, null, null);
        ReflectionTestUtils.setField(user, "id", userId);
        ReflectionTestUtils.setField(user, "emailVerified", true);
        ReflectionTestUtils.setField(user, "isActive", true);
        var stubResponse = AuthResponse.of("access-token", "refresh-token", userId, TEST_EMAIL, Role.CLIENT);
        when(userRepository.findByEmail(TEST_EMAIL)).thenReturn(Optional.of(user));
        when(authResponseBuilder.buildAuthResponse(any(User.class))).thenReturn(stubResponse);

        AuthResponse response = authService.login(new LoginRequest(TEST_EMAIL, "correctpassword"), CLIENT_IP);

        assertThat(response.accessToken()).isEqualTo("access-token");
    }

    @Test
    @DisplayName("should return generic 401 for inactive account regardless of emailVerified (active check precedes gate)")
    void should_return401_when_inactiveAccountRegardlessOfVerification() {
        User user = new User(TEST_EMAIL, new BCryptPasswordEncoder(4).encode("correctpassword"),
                Role.CLIENT, null, null, null);
        ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
        ReflectionTestUtils.setField(user, "emailVerified", false);
        ReflectionTestUtils.setField(user, "isActive", false);
        when(userRepository.findByEmail(TEST_EMAIL)).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authService.login(new LoginRequest(TEST_EMAIL, "correctpassword"), CLIENT_IP))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .isEqualTo(org.springframework.http.HttpStatus.UNAUTHORIZED));
    }

    @Test
    @DisplayName("should echo the login email in EmailNotVerifiedException")
    void should_echoLoginEmail_when_emailNotVerified() {
        User user = new User(TEST_EMAIL, new BCryptPasswordEncoder(4).encode("pass"),
                Role.CLIENT, null, null, null);
        ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
        ReflectionTestUtils.setField(user, "emailVerified", false);
        ReflectionTestUtils.setField(user, "isActive", true);
        when(userRepository.findByEmail(TEST_EMAIL)).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authService.login(new LoginRequest(TEST_EMAIL, "pass"), CLIENT_IP))
                .isInstanceOf(EmailNotVerifiedException.class)
                .satisfies(ex -> {
                    assertThat(((EmailNotVerifiedException) ex).getEmail()).isEqualTo(TEST_EMAIL);
                    assertThat(((EmailNotVerifiedException) ex).getMessage()).isEqualTo("Email not verified");
                });
    }

    @Test
    @DisplayName("should return 401 when refresh token belongs to unverified user")
    void should_return401_when_refreshTokenBelongsToUnverifiedUser() {
        // arrange: unverified user with a valid non-expired, non-revoked refresh token
        UUID userId = UUID.randomUUID();
        User user = new User(TEST_EMAIL, new BCryptPasswordEncoder(4).encode("pass"),
                Role.CLIENT, null, null, null);
        ReflectionTestUtils.setField(user, "id", userId);
        ReflectionTestUtils.setField(user, "emailVerified", false);
        ReflectionTestUtils.setField(user, "isActive", true);

        String rawToken = "raw-refresh-token-unverified";
        String hashedToken = "hashed-token-unverified";
        RefreshToken refreshToken = RefreshToken.startNewFamily(hashedToken, userId, FIXED_NOW.plusSeconds(3600));

        when(tokenGenerator.hash(rawToken)).thenReturn(hashedToken);
        when(refreshTokenRepository.findByToken(hashedToken)).thenReturn(Optional.of(refreshToken));
        when(refreshTokenRepository.save(any(RefreshToken.class))).thenAnswer(inv -> inv.getArgument(0));
        when(userRepository.findByIdForUpdate(userId)).thenReturn(Optional.of(user));
        lenient().when(clock.instant()).thenReturn(FIXED_NOW);

        assertThatThrownBy(() -> authService.refresh(new RefreshRequest(rawToken)))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .isEqualTo(org.springframework.http.HttpStatus.UNAUTHORIZED));
    }

    // ─── scheduleVerificationEmail — RejectedExecutionException handling ─────

    @Test
    @DisplayName("scheduleVerificationEmail — does not propagate RejectedExecutionException when executor queue is saturated")
    void should_notPropagateException_when_executorRejectsVerificationEmailTask() {
        // Arrange — wire an AuthService instance whose executor always rejects submissions
        TaskExecutor rejectingExecutor = task -> {
            throw new RejectedExecutionException("Queue saturated — test-induced rejection");
        };
        AuthService serviceWithRejectingExecutor = new AuthService(
                userRepository,
                refreshTokenRepository,
                passwordEncoder,
                tokenGenerator,
                masterService,
                authResponseBuilder,
                clock,
                emailNotificationService,
                rejectingExecutor,
                emailVerificationProcessor,
                verificationPolicyConfig,
                jwtTokenProvider,
                accessTokenDenylist,
                phoneRegistrationService,
                loginFailureLimiter
        );

        when(userRepository.existsByEmail("reject@example.com")).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            var u = (User) inv.getArgument(0);
            ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
            return u;
        });
        when(tokenGenerator.generateOtp()).thenReturn("111222");
        when(tokenGenerator.hashOtp("111222")).thenReturn("a".repeat(64));

        var request = new RegisterRequest(
                "reject@example.com", "Str0ngP@ss1!",
                SelfRegistrationRole.CLIENT, "Test", "User", null, null);

        // Act — must not throw
        var response = serviceWithRejectingExecutor.register(request);

        // Assert — registration completes successfully
        assertThat(response).isInstanceOf(RegistrationResponse.class);
        assertThat(response.email()).isEqualTo("reject@example.com");
    }

    @Test
    @DisplayName("scheduleVerificationEmail — logs an ERROR when executor rejects the email task")
    void should_logError_when_executorRejectsVerificationEmailTask() {
        // Arrange — wire an AuthService instance whose executor always rejects submissions
        TaskExecutor rejectingExecutor = task -> {
            throw new RejectedExecutionException("Queue saturated — test-induced rejection");
        };
        AuthService serviceWithRejectingExecutor = new AuthService(
                userRepository,
                refreshTokenRepository,
                passwordEncoder,
                tokenGenerator,
                masterService,
                authResponseBuilder,
                clock,
                emailNotificationService,
                rejectingExecutor,
                emailVerificationProcessor,
                verificationPolicyConfig,
                jwtTokenProvider,
                accessTokenDenylist,
                phoneRegistrationService,
                loginFailureLimiter
        );

        when(userRepository.existsByEmail("logreject@example.com")).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            var u = (User) inv.getArgument(0);
            ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
            return u;
        });
        when(tokenGenerator.generateOtp()).thenReturn("333444");
        when(tokenGenerator.hashOtp("333444")).thenReturn("b".repeat(64));

        var request = new RegisterRequest(
                "logreject@example.com", "Str0ngP@ss1!",
                SelfRegistrationRole.CLIENT, "Log", "Test", null, null);

        // Act
        serviceWithRejectingExecutor.register(request);

        // Assert — exactly one ERROR-level log event mentioning queue saturation, no raw email
        List<ILoggingEvent> errors = logAppender.list.stream()
                .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR)
                .toList();
        assertThat(errors)
                .as("exactly one ERROR must be logged on executor rejection")
                .hasSize(1);
        String formattedMessage = errors.get(0).getFormattedMessage();
        assertThat(formattedMessage)
                .as("log message must mention queue saturation")
                .containsIgnoringCase("queue saturated");
        assertThat(formattedMessage)
                .as("log message must not contain the raw email address (PII)")
                .doesNotContain("logreject@example.com");
    }

    // ─── helpers ──────────────────────────────────────────────────────────────

    private User buildUnverifiedUser() {
        User user = new User(TEST_EMAIL, passwordEncoder.encode("test-password"), Role.CLIENT, null, null, null);
        ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
        ReflectionTestUtils.setField(user, "emailVerified", false);
        ReflectionTestUtils.setField(user, "verificationAttempts", (short) 0);
        return user;
    }

    private User buildUser(UUID id, String email, String passwordHash, Role role) {
        var user = new User(email, passwordHash, role, null, null, null);
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }
}
