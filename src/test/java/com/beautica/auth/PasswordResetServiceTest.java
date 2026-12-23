package com.beautica.auth;

import com.beautica.auth.dto.ForgotPasswordRequest;
import com.beautica.auth.dto.ResetPasswordRequest;
import com.beautica.auth.dto.VerifyPasswordResetOtpRequest;
import com.beautica.auth.dto.VerifyPasswordResetOtpResponse;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.exception.ResendThrottledException;
import com.beautica.config.PasswordResetOtpPolicyConfig;
import com.beautica.notification.service.EmailNotificationService;
import com.beautica.user.PasswordResetTicket;
import com.beautica.user.PasswordResetTicketRepository;
import com.beautica.user.RefreshTokenRepository;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("PasswordResetService — unit")
class PasswordResetServiceTest {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetServiceTest.class);

    private static final Instant FIXED_NOW = Instant.parse("2025-06-01T12:00:00Z");

    private static final String RAW_TICKET = "raw-ticket-abc123";
    private static final String HASHED_TICKET = "hashed-ticket-hex64-" + "a".repeat(44);

    private static final String TEST_EMAIL = "user@example.com";
    private static final UUID USER_ID = UUID.randomUUID();

    @Mock
    private PasswordResetTicketRepository passwordResetTicketRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private RefreshTokenRepository refreshTokenRepository;

    @Mock
    private TokenGenerator tokenGenerator;

    @Mock
    private EmailNotificationService emailNotificationService;

    @Mock
    private TokensValidAfterCache tokensValidAfterCache;

    @Mock
    private PasswordResetOtpProcessor passwordResetOtpProcessor;

    @Mock
    private com.beautica.auth.appcheck.AppCheckGuard appCheckGuard;

    @Mock
    private PasswordResetSmsChannel smsChannel;

    @Mock
    private com.beautica.auth.social.UserIdentityRepository identityRepository;

    @Mock
    private com.beautica.common.cache.UserProfileCacheEvictor userProfileCacheEvictor;

    @Mock
    private com.beautica.auth.phoneotp.PhoneOtpService phoneOtpService;

    @Mock
    private com.beautica.user.security.ContactChangeNotifier contactChangeNotifier;

    private PasswordEncoder passwordEncoder;
    private PasswordResetService service;

    @BeforeEach
    void setUp() {
        passwordEncoder = new BCryptPasswordEncoder(4);
        TaskExecutor syncExecutor = Runnable::run;
        Clock fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        var policy = new PasswordResetOtpPolicyConfig(
                Duration.ofMinutes(15), 5, 10, Duration.ofMinutes(15),
                Duration.ofSeconds(60), Duration.ofMinutes(10));

        service = new PasswordResetService(
                passwordResetTicketRepository,
                userRepository,
                refreshTokenRepository,
                tokenGenerator,
                passwordEncoder,
                emailNotificationService,
                syncExecutor,
                tokensValidAfterCache,
                passwordResetOtpProcessor,
                policy,
                fixedClock,
                appCheckGuard,
                smsChannel,
                phoneOtpService,
                contactChangeNotifier,
                identityRepository,
                userProfileCacheEvictor
        );
    }

    // =========================================================================
    // requestReset — happy path (mints + sends OTP)
    // =========================================================================

    @Test
    @DisplayName("requestReset — mints and sends OTP for active+verified user")
    void should_mintAndSendOtp_when_userIsActiveAndVerified() {
        User locked = activeVerifiedUser();
        when(userRepository.findPasswordResetEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(true));
        when(userRepository.findByEmailForUpdate(TEST_EMAIL)).thenReturn(Optional.of(locked));
        when(passwordResetOtpProcessor.isLocked(locked)).thenReturn(false);
        when(tokenGenerator.generateOtp()).thenReturn("123456");
        when(tokenGenerator.hashOtp("123456")).thenReturn("hashedOtp");

        service.requestReset(new ForgotPasswordRequest(TEST_EMAIL));

        assertThat(locked.getPasswordResetCodeHash()).isEqualTo("hashedOtp");
        assertThat(locked.getPasswordResetCodeExpiresAt()).isEqualTo(FIXED_NOW.plusSeconds(900));
        assertThat(locked.getPasswordResetAttempts()).isZero();
        verify(emailNotificationService).sendPasswordResetOtpEmail(eq(locked), eq("123456"));
    }

    @Test
    @DisplayName("requestReset — silent no-op when email is unknown (enumeration protection; decoy work still runs)")
    void should_returnSilently_when_emailUnknown() {
        when(userRepository.findPasswordResetEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.empty());
        when(tokenGenerator.generateOtp()).thenReturn("000000");

        service.requestReset(new ForgotPasswordRequest(TEST_EMAIL));

        // Same decoy-work timing defense as the unverified/inactive cases: performDecoyWork
        // calls the NON-locking findByEmail (never findByEmailForUpdate) as a read-only,
        // discarded-result timing mirror even when the email doesn't exist at all — see
        // PasswordResetService#performDecoyWork. Called once:
        // inside the decoy work.
        verify(userRepository).findByEmail(TEST_EMAIL);
        verify(userRepository, never()).findByEmailForUpdate(any());
        verifyNoInteractions(emailNotificationService);
        verify(passwordResetOtpProcessor, never()).isLocked(any());
    }

    @Test
    @DisplayName("requestReset — silent no-op when user's email is unverified (decoy work still runs, timing defense)")
    void should_returnSilently_when_userUnverified() {
        when(userRepository.findPasswordResetEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(false));
        when(tokenGenerator.generateOtp()).thenReturn("000000");

        service.requestReset(new ForgotPasswordRequest(TEST_EMAIL));

        // performDecoyWork deliberately mirrors the eligible path's lock-escalation lookup
        // for timing-attack defense using the NON-locking findByEmail — it's a read-only,
        // discarded-result call, not a real OTP write, so it's expected here (see
        // PasswordResetService#performDecoyWork). Called once (the pre-read is a scalar projection).
        verify(userRepository).findByEmail(TEST_EMAIL);
        verify(userRepository, never()).findByEmailForUpdate(any());
        verifyNoInteractions(emailNotificationService);
    }

    @Test
    @DisplayName("requestReset — silent no-op when user account is inactive (decoy work still runs, timing defense)")
    void should_returnSilently_when_userInactive() {
        when(userRepository.findPasswordResetEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(false));
        when(tokenGenerator.generateOtp()).thenReturn("000000");

        service.requestReset(new ForgotPasswordRequest(TEST_EMAIL));

        // Same decoy-work timing defense as the unverified case above.
        verify(userRepository).findByEmail(TEST_EMAIL);
        verify(userRepository, never()).findByEmailForUpdate(any());
        verifyNoInteractions(emailNotificationService);
    }

    @Test
    @DisplayName("requestReset — mixed-case, padded email is lower-cased and stripped before the eligibility pre-read")
    void should_queryNormalisedEmail_when_forgotPasswordEmailHasCaseAndWhitespace() {
        // Exact-match projection (UserRepositoryEligibilityProjectionTest): without caller
        // normalisation a real, eligible user typing "User@Example.com " would never get a code.
        when(userRepository.findPasswordResetEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(false));
        when(tokenGenerator.generateOtp()).thenReturn("000000");

        service.requestReset(new ForgotPasswordRequest(" User@EXAMPLE.com  "));

        verify(userRepository).findPasswordResetEligibleByEmail(TEST_EMAIL);
        verify(userRepository).findByEmail(TEST_EMAIL);
    }

    @Test
    @DisplayName("requestReset — performs decoy crypto + DB work on unknown-email no-op (timing defense)")
    void should_performDecoyWork_when_emailUnknown() {
        when(userRepository.findPasswordResetEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.empty());
        when(tokenGenerator.generateOtp()).thenReturn("000000");

        service.requestReset(new ForgotPasswordRequest(TEST_EMAIL));

        verify(tokenGenerator).generateOtp();
        verify(tokenGenerator).hashOtp("000000");
        // Decoy DB round-trip mirroring the eligible path's lock-escalation lookup — via the
        // NON-locking findByEmail, never findByEmailForUpdate (see F1: an ineligible-but-known
        // account must not take a real row lock on the decoy path). Called twice: pre-read +
        // decoy work.
        verify(userRepository).findByEmail(TEST_EMAIL);
        verify(userRepository, never()).findByEmailForUpdate(any());
        verifyNoInteractions(emailNotificationService);
    }

    @Test
    @DisplayName("requestReset — silent no-op when a locked account is (re)requested (anti-brute-force)")
    void should_returnSilently_when_accountLocked() {
                User locked = activeVerifiedUser();
        when(userRepository.findPasswordResetEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(true));
        when(userRepository.findByEmailForUpdate(TEST_EMAIL)).thenReturn(Optional.of(locked));
        when(passwordResetOtpProcessor.isLocked(locked)).thenReturn(true);

        service.requestReset(new ForgotPasswordRequest(TEST_EMAIL));

        verifyNoInteractions(emailNotificationService);
        assertThat(locked.getPasswordResetCodeHash())
                .as("a locked account must never be issued a fresh OTP")
                .isNull();
    }

    @Test
    @DisplayName("requestReset — return200NotThrottled: unauthenticated caller repeating forgot-password within "
            + "cooldown gets a silent no-op, NOT a 429 (anti-enumeration: a 429 here would leak "
            + "account existence via response status alone)")
    void should_return200NotThrottled_when_unauthenticatedCallerRepeatsForgotPasswordWithinCooldown() {
                User locked = activeVerifiedUser();
        // Code was issued 10s ago (otpTtl=15m, so expiresAt = now + 15m - 10s); cooldown 60s
        // means nextAllowed = issuedAt + 60s = (now - 10s) + 60s = now + 50s (still in the future).
        locked.setPasswordResetCodeExpiresAt(FIXED_NOW.plusSeconds(890));
        when(userRepository.findPasswordResetEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.of(true));
        when(userRepository.findByEmailForUpdate(TEST_EMAIL)).thenReturn(Optional.of(locked));
        when(passwordResetOtpProcessor.isLocked(locked)).thenReturn(false);

        service.requestReset(new ForgotPasswordRequest(TEST_EMAIL));

        // No exception at all — requestReset must return normally (200) exactly like every
        // other no-op branch (unknown/inactive/unverified/locked email), so a repeated call
        // within the cooldown cannot be distinguished from those by HTTP status.
        verifyNoInteractions(emailNotificationService);
        // The already-issued, still-live code is left untouched — no OTP is reissued or
        // cleared while inside the cooldown.
        assertThat(locked.getPasswordResetCodeExpiresAt()).isEqualTo(FIXED_NOW.plusSeconds(890));
    }

    // =========================================================================
    // requestResetForUserId — authenticated change-password-from-settings entry point
    // =========================================================================

    @Test
    @DisplayName("requestResetForUserId — mints and sends OTP for the authenticated caller (no anti-enumeration needed)")
    void should_mintAndSendOtp_when_requestedByAuthenticatedUserId() {
        User user = activeVerifiedUser();
        when(userRepository.findPasswordResetSmsBranchById(USER_ID)).thenReturn(Optional.of(false));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
        when(passwordResetOtpProcessor.isLocked(user)).thenReturn(false);
        when(tokenGenerator.generateOtp()).thenReturn("654321");
        when(tokenGenerator.hashOtp("654321")).thenReturn("hashedOtp2");

        service.requestResetForUserId(USER_ID);

        assertThat(user.getPasswordResetCodeHash()).isEqualTo("hashedOtp2");
        verify(emailNotificationService).sendPasswordResetOtpEmail(eq(user), eq("654321"));
        // No email-lookup at all — the caller is identified purely by userId.
        verify(userRepository, never()).findByEmail(any());
    }

    @Test
    @DisplayName("requestResetForUserId — throws NotFoundException when the user row is missing (defensive)")
    void should_throwNotFound_when_userIdMissing() {
        when(userRepository.findPasswordResetSmsBranchById(USER_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.requestResetForUserId(USER_ID))
                .isInstanceOf(NotFoundException.class);

        verifyNoInteractions(emailNotificationService);
    }

    @Test
    @DisplayName("requestResetForUserId — zero duplication: shares mintAndSendOtp cooldown/lock logic with requestReset")
    void should_throwResendThrottled_when_authenticatedCallerWithinCooldown() {
        User user = activeVerifiedUser();
        user.setPasswordResetCodeExpiresAt(FIXED_NOW.plusSeconds(890));
        when(userRepository.findPasswordResetSmsBranchById(USER_ID)).thenReturn(Optional.of(false));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
        when(passwordResetOtpProcessor.isLocked(user)).thenReturn(false);

        assertThatThrownBy(() -> service.requestResetForUserId(USER_ID))
                .isInstanceOf(ResendThrottledException.class);

        verifyNoInteractions(emailNotificationService);
    }

    // =========================================================================
    // verifyOtp — thin delegate to PasswordResetOtpProcessor
    // =========================================================================

    @Test
    @DisplayName("verifyOtp — delegates to PasswordResetOtpProcessor and wraps the raw ticket")
    void should_delegateToProcessor_when_verifyOtpCalled() {
        var request = new VerifyPasswordResetOtpRequest(TEST_EMAIL, "123456");
        when(passwordResetOtpProcessor.verifyAndIssueTicket(request)).thenReturn(RAW_TICKET);

        VerifyPasswordResetOtpResponse response = service.verifyOtp(request);

        assertThat(response.resetTicket()).isEqualTo(RAW_TICKET);
        verify(passwordResetOtpProcessor).verifyAndIssueTicket(request);
    }

    // =========================================================================
    // resetPassword — happy path
    // =========================================================================

    @Test
    @DisplayName("resetPassword — updates password hash and marks ticket used on valid resetTicket")
    void should_resetPassword_when_validTicketAndPassword() {
        PasswordResetTicket ticket = validTicket();
        User user = activeVerifiedUser();
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.of(ticket));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

        service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!"));

        assertThat(passwordEncoder.matches("NewValidPass1!", user.getPasswordHash())).isTrue();
        assertThat(ticket.isUsed()).isTrue();
    }

    @Test
    @DisplayName("resetPassword — revokes all refresh tokens (global logout) on success")
    void should_revokeAllRefreshTokens_when_resetSucceeds() {
        PasswordResetTicket ticket = validTicket();
        User user = activeVerifiedUser();
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.of(ticket));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

        service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!"));

        verify(refreshTokenRepository).deleteByUserId(USER_ID);
    }

    @Test
    @DisplayName("resetPassword — stamps tokensValidAfter and evicts the cache entry (revokes outstanding access tokens)")
    void should_stampTokensValidAfterAndEvictCache_when_resetSucceeds() {
        PasswordResetTicket ticket = validTicket();
        User user = activeVerifiedUser();
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.of(ticket));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

        service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!"));

        assertThat(user.getTokensValidAfter()).isEqualTo(FIXED_NOW);
        verify(tokensValidAfterCache).invalidate(USER_ID);
    }

    @Test
    @DisplayName("resetPassword — defers tokensValidAfter cache eviction to afterCommit, never fires it synchronously inline")
    void should_deferCacheEviction_toAfterCommit_when_transactionSynchronizationActive() {
        PasswordResetTicket ticket = validTicket();
        User user = activeVerifiedUser();
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.of(ticket));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!"));

            verify(tokensValidAfterCache, never()).invalidate(any());

            List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
            assertThat(syncs).isNotEmpty();

            syncs.forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        verify(tokensValidAfterCache).invalidate(USER_ID);
    }

    @Test
    @DisplayName("resetPassword — invalidates all other outstanding reset tickets after success (defence in depth)")
    void should_supersedeOtherResetTickets_when_resetSucceeds() {
        PasswordResetTicket ticket = validTicket();
        User user = activeVerifiedUser();
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.of(ticket));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

        service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!"));

        verify(passwordResetTicketRepository).markAllUsedByUserId(USER_ID);
    }

    @Test
    @DisplayName("resetPassword — issues no new session and revokes existing ones (no auto-login)")
    void should_notReturnTokens_when_resetSucceeds() {
        PasswordResetTicket ticket = validTicket();
        User user = activeVerifiedUser();
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.of(ticket));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

        service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!"));

        verify(refreshTokenRepository).deleteByUserId(USER_ID);
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    @DisplayName("resetPassword — ticket whose expiresAt EQUALS now is still valid (boundary: expiry is strict isBefore)")
    void should_resetPassword_when_ticketExpiresExactlyAtNow() {
        PasswordResetTicket boundaryTicket = new PasswordResetTicket(HASHED_TICKET, USER_ID, FIXED_NOW);
        User user = activeVerifiedUser();
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.of(boundaryTicket));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

        service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!"));

        assertThat(passwordEncoder.matches("NewValidPass1!", user.getPasswordHash())).isTrue();
        assertThat(boundaryTicket.isUsed()).isTrue();
    }


    // =========================================================================
    // resetPassword — oracle protection (identical 400 for all failure modes)
    // =========================================================================

    @Test
    @DisplayName("resetPassword — throws generic 400 when ticket is unknown (not in DB)")
    void should_throwGeneric400_when_ticketUnknown() {
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!")))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(be.getMessage()).isEqualTo("Invalid or expired reset token");
                });
    }

    @Test
    @DisplayName("resetPassword — throws generic 400 when ticket has already been used")
    void should_throwGeneric400_when_ticketAlreadyUsed() {
        PasswordResetTicket usedTicket = usedTicket();
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(activeVerifiedUser()));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.of(usedTicket));

        assertThatThrownBy(() -> service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!")))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    @DisplayName("resetPassword — throws generic 400 when ticket is expired")
    void should_throwGeneric400_when_ticketExpired() {
        PasswordResetTicket expiredTicket = expiredTicket();
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(activeVerifiedUser()));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.of(expiredTicket));

        assertThatThrownBy(() -> service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!")))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    @DisplayName("resetPassword — 400 message is byte-identical for used, expired, and unknown ticket (no oracle)")
    void should_returnIdenticalMessage_for_usedExpiredAndUnknownTicket() {
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(activeVerifiedUser()));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.of(usedTicket()));
        String usedMsg = captureExceptionMessage(() ->
                service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!")));

        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.of(expiredTicket()));
        String expiredMsg = captureExceptionMessage(() ->
                service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!")));

        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET)).thenReturn(Optional.empty());
        String unknownMsg = captureExceptionMessage(() ->
                service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!")));

        assertThat(usedMsg).isEqualTo(expiredMsg).isEqualTo(unknownMsg);
    }

    @Test
    @DisplayName("resetPassword — B689 D22 lock order: ticket owner (scalar), users row, then the ticket row")
    void should_lockUserBeforeTicket_when_resetting() {
        User user = activeVerifiedUser();
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET))
                .thenReturn(Optional.of(validTicket()));

        service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!"));

        var order = org.mockito.Mockito.inOrder(passwordResetTicketRepository, userRepository);
        order.verify(passwordResetTicketRepository).findUserIdByTicketHash(HASHED_TICKET);
        order.verify(userRepository).findByIdForUpdate(USER_ID);
        order.verify(passwordResetTicketRepository).findByTicketHashForUpdate(HASHED_TICKET);
    }

    @Test
    @DisplayName("resetPassword — B689 D22: a pending emailed code is cleared, the cumulative lockout is kept")
    void should_clearEmailedCodeAndKeepLockout_when_resetSucceeds() {
        User user = activeVerifiedUser();
        user.setPasswordResetCodeHash("pending-code-hash");
        user.setPasswordResetCodeExpiresAt(FIXED_NOW.plusSeconds(600));
        user.setPasswordResetAttempts((short) 3);
        ReflectionTestUtils.setField(user, "passwordResetFailedTotal", (short) 7);
        ReflectionTestUtils.setField(user, "passwordResetLockedUntil", FIXED_NOW.plusSeconds(60));
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET))
                .thenReturn(Optional.of(validTicket()));

        service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!"));

        assertThat(user.getPasswordResetCodeHash()).isNull();
        assertThat(user.getPasswordResetCodeExpiresAt()).isNull();
        assertThat(user.getPasswordResetAttempts()).isZero();
        assertThat(user).extracting("passwordResetFailedTotal").hasToString("7");
        assertThat(user).extracting("passwordResetLockedUntil").isEqualTo(FIXED_NOW.plusSeconds(60));
    }

    // =========================================================================
    // Fixture helpers
    // =========================================================================

    private User activeVerifiedUser() {
        var user = new User(TEST_EMAIL, "oldHashedPw", com.beautica.auth.Role.CLIENT, "Anna", "Test", null);
        ReflectionTestUtils.setField(user, "id", USER_ID);
        ReflectionTestUtils.setField(user, "isActive", true);
        ReflectionTestUtils.setField(user, "emailVerified", true);
        return user;
    }

    private User unverifiedUser() {
        var user = new User(TEST_EMAIL, "hash", com.beautica.auth.Role.CLIENT, "Anna", "Test", null);
        ReflectionTestUtils.setField(user, "id", USER_ID);
        ReflectionTestUtils.setField(user, "isActive", true);
        ReflectionTestUtils.setField(user, "emailVerified", false);
        return user;
    }

    private User inactiveUser() {
        var user = new User(TEST_EMAIL, "hash", com.beautica.auth.Role.CLIENT, "Anna", "Test", null);
        ReflectionTestUtils.setField(user, "id", USER_ID);
        ReflectionTestUtils.setField(user, "isActive", false);
        ReflectionTestUtils.setField(user, "emailVerified", true);
        return user;
    }

    private PasswordResetTicket validTicket() {
        return new PasswordResetTicket(HASHED_TICKET, USER_ID, FIXED_NOW.plusSeconds(600));
    }

    private PasswordResetTicket usedTicket() {
        var t = new PasswordResetTicket(HASHED_TICKET, USER_ID, FIXED_NOW.plusSeconds(600));
        t.markUsed();
        return t;
    }

    private PasswordResetTicket expiredTicket() {
        return new PasswordResetTicket(HASHED_TICKET, USER_ID, FIXED_NOW.minusSeconds(1));
    }

    private String captureExceptionMessage(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Expected BusinessException was not thrown");
        } catch (BusinessException ex) {
            return ex.getMessage();
        }
    }

    // ── B516 — channel from the account, App Check on the phone branch (AUTH-12, AUTH-15, AUTH-D18) ──

    private static final String PHONE = "+380671234567";

    private User phoneOnlyUser() {
        var user = User.registerWithVerifiedPhone(PHONE, "hash", com.beautica.auth.Role.CLIENT, "Anna", null, null,
                FIXED_NOW.minusSeconds(3600));
        ReflectionTestUtils.setField(user, "id", USER_ID);
        return user;
    }

    @Test
    @DisplayName("B516: forgot by phone on an account with a confirmed email -> emailed code, no SMS")
    void should_emailCode_when_phoneIdentifierAndConfirmedEmail() {
        User user = activeVerifiedUser();
        user.markPhoneVerified(PHONE, FIXED_NOW.minusSeconds(60));
        when(userRepository.findByVerifiedPhoneForUpdate(PHONE)).thenReturn(Optional.of(user));
        when(tokenGenerator.generateOtp()).thenReturn("123456");
        when(tokenGenerator.hashOtp("123456")).thenReturn("hashedOtp");

        service.requestReset(new ForgotPasswordRequest(null, "067 123 45 67"));

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(appCheckGuard, userRepository);
        order.verify(appCheckGuard).checkCurrentRequest();
        order.verify(userRepository).findByVerifiedPhoneForUpdate(PHONE);
        verify(emailNotificationService).sendPasswordResetOtpEmail(eq(user), eq("123456"));
        verify(smsChannel, never()).sendAfterCommit(any());
    }

    @Test
    @DisplayName("B516: forgot by phone on an account without email -> SMS code to the verified phone")
    void should_sendSms_when_phoneIdentifierAndNoEmail() {
        when(userRepository.findByVerifiedPhoneForUpdate(PHONE)).thenReturn(Optional.of(phoneOnlyUser()));
        when(smsChannel.cooldownRemainingSeconds(null)).thenReturn(Optional.empty());

        service.requestReset(new ForgotPasswordRequest(null, PHONE));

        verify(smsChannel).sendAfterCommit(PHONE);
        verifyNoInteractions(emailNotificationService);
    }

    @Test
    @DisplayName("B516: a reset SMS request stamps the cooldown on the locked account row, and the next request reads that stamp")
    void should_stampCooldownOnLockedRow_when_smsRequested() {
        User user = phoneOnlyUser();
        when(userRepository.findByVerifiedPhoneForUpdate(PHONE)).thenReturn(Optional.of(user));
        when(smsChannel.cooldownRemainingSeconds(null)).thenReturn(Optional.empty());
        when(smsChannel.cooldownRemainingSeconds(FIXED_NOW)).thenReturn(Optional.of(60L));

        service.requestReset(new ForgotPasswordRequest(null, PHONE));
        service.requestReset(new ForgotPasswordRequest(null, PHONE));

        assertThat(user.getPasswordResetSmsSentAt()).isEqualTo(FIXED_NOW);
        verify(smsChannel, times(1)).sendAfterCommit(PHONE);
    }

    @Test
    @DisplayName("B516: forgot by an unknown phone sends nothing, but App Check still ran first")
    void should_sendNothing_when_phoneUnknown() {
        when(userRepository.findByVerifiedPhoneForUpdate(PHONE)).thenReturn(Optional.empty());
        when(tokenGenerator.generateOtp()).thenReturn("000000");

        service.requestReset(new ForgotPasswordRequest(null, PHONE));

        verify(appCheckGuard).checkCurrentRequest();
        verify(smsChannel, never()).sendAfterCommit(any());
        verifyNoInteractions(emailNotificationService);
    }

    @Test
    @DisplayName("B516: forgot by email never runs App Check and never sends an SMS")
    void should_skipAppCheckAndSms_when_emailIdentifier() {
        when(userRepository.findPasswordResetEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.empty());
        when(tokenGenerator.generateOtp()).thenReturn("000000");

        service.requestReset(new ForgotPasswordRequest(null, TEST_EMAIL));

        verifyNoInteractions(appCheckGuard, smsChannel);
    }

    @Test
    @DisplayName("B516: forgot by phone within the SMS cooldown is a silent no-op (no 429 oracle)")
    void should_sendNothingSilently_when_smsCooldownRunning() {
        when(userRepository.findByVerifiedPhoneForUpdate(PHONE)).thenReturn(Optional.of(phoneOnlyUser()));
        when(smsChannel.cooldownRemainingSeconds(any())).thenReturn(Optional.of(30L));

        service.requestReset(new ForgotPasswordRequest(null, PHONE));

        verify(smsChannel, never()).sendAfterCommit(any());
    }

    @Test
    @DisplayName("B516: change-password for an account without email runs App Check BEFORE the row lock, then sends the SMS")
    void should_checkAppAndSendSms_when_changePasswordWithoutEmail() {
        when(userRepository.findPasswordResetSmsBranchById(USER_ID)).thenReturn(Optional.of(true));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(phoneOnlyUser()));
        when(smsChannel.cooldownRemainingSeconds(null)).thenReturn(Optional.empty());

        service.requestResetForUserId(USER_ID);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(userRepository, appCheckGuard, smsChannel);
        order.verify(userRepository).findPasswordResetSmsBranchById(USER_ID);
        order.verify(appCheckGuard).checkCurrentRequest();
        order.verify(userRepository).findByIdForUpdate(USER_ID);
        order.verify(smsChannel).sendAfterCommit(PHONE);
        verifyNoInteractions(emailNotificationService);
    }

    @Test
    @DisplayName("B516: change-password by SMS on a locked account sends nothing and answers no 429")
    void should_sendNothing_when_changePasswordSmsBranchAccountLocked() {
        User user = phoneOnlyUser();
        when(userRepository.findPasswordResetSmsBranchById(USER_ID)).thenReturn(Optional.of(true));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
        when(passwordResetOtpProcessor.isLocked(user)).thenReturn(true);

        service.requestResetForUserId(USER_ID);

        verify(smsChannel, never()).sendAfterCommit(any());
        assertThat(user.getPasswordResetSmsSentAt()).isNull();
    }

    @Test
    @DisplayName("B516: change-password for a legacy account with neither a confirmed email nor a verified phone emails the code to its stored address, without App Check or SMS")
    void should_emailStoredAddress_when_changePasswordWithoutConfirmedEmailOrVerifiedPhone() {
        User user = unverifiedUser();
        when(userRepository.findPasswordResetSmsBranchById(USER_ID)).thenReturn(Optional.of(false));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
        when(tokenGenerator.generateOtp()).thenReturn("123456");
        when(tokenGenerator.hashOtp("123456")).thenReturn("hashedOtp");

        service.requestResetForUserId(USER_ID);

        verify(emailNotificationService).sendPasswordResetOtpEmail(eq(user), eq("123456"));
        verifyNoInteractions(appCheckGuard, smsChannel);
    }

    @Test
    @DisplayName("B516: change-password within the SMS cooldown -> 429 with Retry-After")
    void should_throw429_when_changePasswordSmsCooldownRunning() {
        when(userRepository.findPasswordResetSmsBranchById(USER_ID)).thenReturn(Optional.of(true));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(phoneOnlyUser()));
        when(smsChannel.cooldownRemainingSeconds(any())).thenReturn(Optional.of(42L));

        assertThatThrownBy(() -> service.requestResetForUserId(USER_ID))
                .isInstanceOfSatisfying(ResendThrottledException.class,
                        e -> assertThat(e.getRetryAfterSeconds()).isEqualTo(42L));

        verify(smsChannel, never()).sendAfterCommit(any());
    }

    @Test
    @DisplayName("B516: change-password with a confirmed email AND a verified phone -> email only, no App Check")
    void should_emailOnly_when_changePasswordWithConfirmedEmail() {
        User user = activeVerifiedUser();
        user.markPhoneVerified(PHONE, FIXED_NOW.minusSeconds(60));
        when(userRepository.findPasswordResetSmsBranchById(USER_ID)).thenReturn(Optional.of(false));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
        when(tokenGenerator.generateOtp()).thenReturn("123456");
        when(tokenGenerator.hashOtp("123456")).thenReturn("hashedOtp");

        service.requestResetForUserId(USER_ID);

        verify(emailNotificationService).sendPasswordResetOtpEmail(eq(user), eq("123456"));
        verifyNoInteractions(appCheckGuard, smsChannel);
    }

    // ── Phone-first hardening — AUTH-D27 (c) slot burn, AUTH-D26 (a) reset notice ──

    private static final com.beautica.auth.phoneotp.PhoneOtpPurpose RESET =
            com.beautica.auth.phoneotp.PhoneOtpPurpose.PASSWORD_RESET;

    @Test
    @DisplayName("should_burnPhoneSlot_when_forgotByUnknownUaMobile")
    void should_burnPhoneSlot_when_forgotByUnknownUaMobile() {
        when(userRepository.findByVerifiedPhoneForUpdate(PHONE)).thenReturn(Optional.empty());
        when(tokenGenerator.generateOtp()).thenReturn("000000");

        service.requestReset(new ForgotPasswordRequest(null, PHONE));

        verify(phoneOtpService).burnSlot(PHONE, RESET);
        verify(smsChannel, never()).sendAfterCommit(any());
    }

    @Test
    @DisplayName("should_burnPhoneSlot_when_forgotByPhoneGoesToEmailChannel")
    void should_burnPhoneSlot_when_forgotByPhoneGoesToEmailChannel() {
        User user = activeVerifiedUser();
        user.markPhoneVerified(PHONE, FIXED_NOW.minusSeconds(60));
        when(userRepository.findByVerifiedPhoneForUpdate(PHONE)).thenReturn(Optional.of(user));
        when(tokenGenerator.generateOtp()).thenReturn("123456");
        when(tokenGenerator.hashOtp("123456")).thenReturn("hashedOtp");

        service.requestReset(new ForgotPasswordRequest(null, PHONE));

        verify(phoneOtpService).burnSlot(PHONE, RESET);
        verify(emailNotificationService).sendPasswordResetOtpEmail(eq(user), eq("123456"));
    }

    @Test
    @DisplayName("should_burnPhoneSlot_when_forgotByPhoneWithinCooldown")
    void should_burnPhoneSlot_when_forgotByPhoneWithinCooldown() {
        when(userRepository.findByVerifiedPhoneForUpdate(PHONE)).thenReturn(Optional.of(phoneOnlyUser()));
        when(smsChannel.cooldownRemainingSeconds(any())).thenReturn(Optional.of(30L));

        service.requestReset(new ForgotPasswordRequest(null, PHONE));

        verify(phoneOtpService).burnSlot(PHONE, RESET);
        verify(smsChannel, never()).sendAfterCommit(any());
    }

    @Test
    @DisplayName("should_burnPhoneSlot_when_forgotByPhoneOnLockedAccount")
    void should_burnPhoneSlot_when_forgotByPhoneOnLockedAccount() {
        User user = phoneOnlyUser();
        when(userRepository.findByVerifiedPhoneForUpdate(PHONE)).thenReturn(Optional.of(user));
        when(passwordResetOtpProcessor.isLocked(user)).thenReturn(true);

        service.requestReset(new ForgotPasswordRequest(null, PHONE));

        verify(phoneOtpService).burnSlot(PHONE, RESET);
        verify(smsChannel, never()).sendAfterCommit(any());
    }

    @Test
    @DisplayName("should_notBurnSlot_when_smsActuallySent")
    void should_notBurnSlot_when_smsActuallySent() {
        when(userRepository.findByVerifiedPhoneForUpdate(PHONE)).thenReturn(Optional.of(phoneOnlyUser()));
        when(smsChannel.cooldownRemainingSeconds(null)).thenReturn(Optional.empty());

        service.requestReset(new ForgotPasswordRequest(null, PHONE));

        verify(smsChannel).sendAfterCommit(PHONE);
        verify(phoneOtpService, never()).burnSlot(any(), any());
    }

    @Test
    @DisplayName("should_notBurnSlot_when_identifierIsNoUaMobile")
    void should_notBurnSlot_when_identifierIsNoUaMobile() {
        when(tokenGenerator.generateOtp()).thenReturn("000000");

        service.requestReset(new ForgotPasswordRequest(null, "+4915112345678"));

        verifyNoInteractions(phoneOtpService);
    }

    @Test
    @DisplayName("should_notBurnSlot_when_forgotByEmail")
    void should_notBurnSlot_when_forgotByEmail() {
        when(userRepository.findPasswordResetEligibleByEmail(TEST_EMAIL)).thenReturn(Optional.empty());
        when(tokenGenerator.generateOtp()).thenReturn("000000");

        service.requestReset(new ForgotPasswordRequest(null, TEST_EMAIL));

        verifyNoInteractions(phoneOtpService);
    }

    @Test
    @DisplayName("resetPassword — a successful reset raises the security notice and sends no SMS")
    void should_sendSecurityNotice_when_passwordResetSucceeds() {
        User user = activeVerifiedUser();
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.of(USER_ID));
        when(passwordResetTicketRepository.findByTicketHashForUpdate(HASHED_TICKET))
                .thenReturn(Optional.of(validTicket()));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

        service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!"));

        verify(contactChangeNotifier).passwordReset(eq(user), any());
        verifyNoInteractions(smsChannel, phoneOtpService);
    }

    @Test
    @DisplayName("resetPassword — an invalid ticket raises no security notice")
    void should_sendNoNotice_when_resetTicketInvalid() {
        when(tokenGenerator.hash(RAW_TICKET)).thenReturn(HASHED_TICKET);
        when(passwordResetTicketRepository.findUserIdByTicketHash(HASHED_TICKET)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.resetPassword(new ResetPasswordRequest(RAW_TICKET, "NewValidPass1!")))
                .isInstanceOf(BusinessException.class);

        verifyNoInteractions(contactChangeNotifier);
    }
}
