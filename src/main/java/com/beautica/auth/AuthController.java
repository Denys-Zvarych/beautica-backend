package com.beautica.auth;

import com.beautica.auth.appcheck.RequireAppCheck;
import com.beautica.auth.dto.AuthResponse;
import com.beautica.auth.dto.ForgotPasswordRequest;
import com.beautica.auth.dto.InviteAcceptRequest;
import com.beautica.auth.dto.RegistrationResponse;
import com.beautica.auth.dto.InvitePreviewResponse;
import com.beautica.auth.dto.InviteRequest;
import com.beautica.auth.dto.InviteResponse;
import com.beautica.auth.dto.LoginRequest;
import com.beautica.auth.dto.LogoutRequest;
import com.beautica.auth.dto.RefreshRequest;
import com.beautica.auth.dto.RegisterIndependentMasterRequest;
import com.beautica.auth.dto.RegisterRequest;
import com.beautica.auth.dto.ResendVerificationRequest;
import com.beautica.auth.dto.ResetPasswordRequest;
import com.beautica.auth.dto.VerifyEmailRequest;
import com.beautica.auth.dto.VerifyPasswordResetOtpRequest;
import com.beautica.auth.dto.VerifyPasswordResetOtpResponse;
import com.beautica.auth.filter.ClientIpResolver;
import com.beautica.auth.social.ProviderEmailAdopter;
import com.beautica.common.ApiResponse;
import com.beautica.common.security.AuthenticationUtils;
import com.beautica.common.security.BearerTokenExtractor;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/auth")
@Validated
public class AuthController {

    private final AuthService authService;
    private final InviteService inviteService;
    private final PasswordResetService passwordResetService;
    private final ClientIpResolver clientIpResolver;
    private final ProviderEmailAdopter providerEmailAdopter;

    public AuthController(AuthService authService,
                          InviteService inviteService,
                          PasswordResetService passwordResetService,
                          ClientIpResolver clientIpResolver,
                          ProviderEmailAdopter providerEmailAdopter) {
        this.providerEmailAdopter = providerEmailAdopter;
        this.authService = authService;
        this.inviteService = inviteService;
        this.passwordResetService = passwordResetService;
        this.clientIpResolver = clientIpResolver;
    }

    @PostMapping("/register")
    public ResponseEntity<ApiResponse<RegistrationResponse>> register(
            @Valid @RequestBody RegisterRequest request
    ) {
        RegistrationResponse response = authService.register(request);
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    @PostMapping("/register/independent-master")
    public ResponseEntity<ApiResponse<RegistrationResponse>> registerIndependentMaster(
            @Valid @RequestBody RegisterIndependentMasterRequest request
    ) {
        RegistrationResponse response = authService.registerIndependentMaster(request);
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<AuthResponse>> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest
    ) {
        // AUTH-D27 (e): the lockout counts an IPv6 client per /64, IPv4 per address — the login bucket's key.
        AuthResponse response = authService.login(request, ClientIpResolver.prefixKey(clientIpResolver.resolve(httpRequest)));
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<AuthResponse>> refresh(
            @Valid @RequestBody RefreshRequest request
    ) {
        AuthResponse response = authService.refresh(request);
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    @PostMapping("/verify-email")
    public ResponseEntity<ApiResponse<AuthResponse>> verifyEmail(
            @Valid @RequestBody VerifyEmailRequest request) {
        AuthResponse response = authService.verifyEmail(request);
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    @PostMapping("/resend-verification")
    public ResponseEntity<ApiResponse<RegistrationResponse>> resendVerification(
            @Valid @RequestBody ResendVerificationRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(authService.resendVerification(request)));
    }

    /**
     * Initiates a password reset for the given email address by emailing a 6-digit OTP
     * (Phase A3 — replaces the old emailed reset-link flow).
     *
     * <p>Always returns a generic 200 regardless of whether the email is known, verified, or
     * active — enumeration protection is the primary goal. The only observable difference
     * between a real user and a phantom address is whether an OTP email arrives in the inbox.
     *
     * <p>Rate-limited per IP via the {@code forgotPasswordBuckets} bucket (3 requests/hour
     * by default). A 429 with {@code Retry-After: 3600} is returned when exhausted. A separate
     * per-account cooldown (60 s) is also enforced by the service, but it never surfaces as a
     * 429 here — {@code requestReset} passes {@code suppressCooldownThrottle=true} so this
     * endpoint stays a byte-identical 200 even mid-cooldown (see
     * {@link PasswordResetService#mintAndSendOtp}'s javadoc). Only the authenticated
     * {@code POST /users/me/change-password/request-otp} entry point surfaces the 429, since
     * no anti-enumeration property needs protecting there.
     */
    @PostMapping("/forgot-password")
    public ResponseEntity<ApiResponse<Void>> forgotPassword(
            @Valid @RequestBody ForgotPasswordRequest request) {
        passwordResetService.requestReset(request);
        // B516 (AUTH-12 / D6): one body for every identifier and every channel — never names email or SMS.
        return ResponseEntity.ok(ApiResponse.ok(null,
                "If an account exists, a reset code has been sent."));
    }

    /**
     * Verifies the 6-digit OTP emailed by {@link #forgotPassword} and, on success, returns a
     * single-use {@code resetTicket} the client must submit to {@link #resetPassword}.
     *
     * <p>Invalid, expired, exhausted, and locked-account states all surface as the same
     * generic {@code INVALID_CODE} / {@code CODE_EXPIRED} shapes used by
     * {@code POST /auth/verify-email} (no oracle) — see
     * {@link PasswordResetOtpProcessor#verifyAndIssueTicket}.
     *
     * <p>Rate-limited per IP via the {@code verifyPasswordResetOtpBuckets} bucket
     * (10 requests/15 min by default), mirroring {@code verifyEmailBuckets}.
     */
    @PostMapping("/verify-password-reset-otp")
    public ResponseEntity<ApiResponse<VerifyPasswordResetOtpResponse>> verifyPasswordResetOtp(
            @Valid @RequestBody VerifyPasswordResetOtpRequest request) {
        VerifyPasswordResetOtpResponse response = passwordResetService.verifyOtp(request);
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    /**
     * Completes a password reset using the raw {@code resetTicket} minted by
     * {@link #verifyPasswordResetOtp}.
     *
     * <p>On success the user's password is updated and all existing sessions are terminated.
     * No auth tokens are returned — the client must route to the login screen.
     *
     * <p>Invalid, used, and expired tickets all produce the same generic 400 (no oracle).
     * Bean-validation failures (blank ticket, short password) return the standard 400
     * validation envelope from {@code GlobalExceptionHandler}.
     *
     * <p>Rate-limited via the shared {@code resetPasswordBuckets} bucket. 429 with
     * {@code Retry-After: 3600} when exhausted.
     */
    @PostMapping("/reset-password")
    public ResponseEntity<ApiResponse<Void>> resetPassword(
            @Valid @RequestBody ResetPasswordRequest request) {
        passwordResetService.resetPassword(request);
        return ResponseEntity.ok(ApiResponse.ok(null, "Password has been reset. Please sign in."));
    }

    // B687 (D11): public — the refresh token in the body is the credential; the bearer is optional.
    @PostMapping("/logout")
    @Operation(operationId = "logout", summary = "Sign out this device",
            description = "Ends the session of the refresh token in the body (its whole rotation chain). 204 also for "
                    + "an unknown token; 400 for a missing or blank one. A bearer is optional.")
    public ResponseEntity<Void> logout(@Valid @RequestBody LogoutRequest body, HttpServletRequest request,
                                       Authentication authentication) {
        UUID callerId = authentication != null && authentication.getDetails() instanceof UUID id ? id : null;
        authService.logout(body.refreshToken(), callerId, BearerTokenExtractor.extract(request));
        return ResponseEntity.noContent().build();
    }

    // B520: the invitee gets one SMS (AUTH-54 — App Check before the handler; AUTH-52 caps in the service).
    @PostMapping("/invite")
    @RequireAppCheck
    @PreAuthorize("hasRole('SALON_OWNER')")
    public ResponseEntity<ApiResponse<InviteResponse>> sendInvite(
            @Valid @RequestBody InviteRequest request,
            Authentication authentication
    ) {
        UUID callerId = AuthenticationUtils.userId(authentication);
        InviteResponse response = inviteService.sendInvite(request, callerId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(response));
    }

    @GetMapping("/invite/validate")
    public ResponseEntity<ApiResponse<InvitePreviewResponse>> validateInvite(
            @RequestParam @NotBlank @Size(max = 512, message = "Token is invalid") String token
    ) {
        InvitePreviewResponse response = inviteService.previewInvite(token);
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    @PostMapping("/invite/accept")
    public ResponseEntity<ApiResponse<AuthResponse>> acceptInvite(
            @Valid @RequestBody InviteAcceptRequest request
    ) {
        AuthResponse response = inviteService.acceptInvite(request);
        if (request.hasSocialTicket()) {
            response = withProviderEmail(response);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(response));
    }

    /** B689 (D4) — after a social invite accept committed; it never fails the accept. */
    private AuthResponse withProviderEmail(AuthResponse response) {
        ProviderEmailAdopter.Adoption adoption =
                providerEmailAdopter.adoptNewAccount(response.userId(), ProviderEmailAdopter.Mode.INVITE);
        return adoption.adopted() ? response.withEmail(adoption.email()) : response;
    }
}
