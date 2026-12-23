package com.beautica.auth.social;

import com.beautica.auth.dto.AuthResponse;
import com.beautica.auth.filter.ClientIpResolver;
import com.beautica.auth.social.dto.GoogleSignInRequest;
import com.beautica.auth.social.dto.SocialLinkLoginRequest;
import com.beautica.auth.social.dto.SocialRegisterRequest;
import com.beautica.auth.social.dto.SocialSignInResponse;
import com.beautica.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * B672 (AUTH-98 … AUTH-102, AUTH-119) — public social sign-in endpoints. HTTP only: the provider-flag gate comes
 * FIRST (a disabled provider is refused before any token is verified or any ticket touched, D15), then the services
 * do the work. Per-IP Bucket4j limits run in {@code AuthRateLimitFilter} before this controller (D9). No App Check:
 * none of these sends an SMS.
 */
@RestController
@RequestMapping("/api/v1/auth/social")
@Tag(name = "Social sign-in", description = "Sign in with Google or Apple (public)")
public class SocialAuthController {

    private final SocialProviderGate gate;
    private final GoogleTokenVerifier googleTokenVerifier;
    private final SocialSignInService signInService;
    private final SocialRegistrationService registrationService;
    private final SocialLinkLoginService linkLoginService;
    private final ClientIpResolver clientIpResolver;
    private final ProviderEmailAdopter providerEmailAdopter;

    public SocialAuthController(SocialProviderGate gate, GoogleTokenVerifier googleTokenVerifier,
                                SocialSignInService signInService, SocialRegistrationService registrationService,
                                SocialLinkLoginService linkLoginService, ClientIpResolver clientIpResolver,
                                ProviderEmailAdopter providerEmailAdopter) {
        this.providerEmailAdopter = providerEmailAdopter;
        this.gate = gate;
        this.googleTokenVerifier = googleTokenVerifier;
        this.signInService = signInService;
        this.registrationService = registrationService;
        this.linkLoginService = linkLoginService;
        this.clientIpResolver = clientIpResolver;
    }

    @Operation(operationId = "socialGoogleSignIn", summary = "Continue with Google",
            description = "Always 200 with outcome SIGNED_IN (auth), SIGNUP_REQUIRED (socialTicket, suggestedName, "
                    + "maskedEmail) or ACCOUNT_EXISTS (socialTicket, maskedEmail). 401 SOCIAL_TOKEN_INVALID (bad, "
                    + "stale or replayed token); 403 SOCIAL_PROVIDER_DISABLED; 503 SOCIAL_PROVIDER_UNAVAILABLE "
                    + "(Retry-After); 429; an inactive account gets the password-login 401.")
    @PostMapping("/google")
    public ResponseEntity<ApiResponse<SocialSignInResponse>> google(@Valid @RequestBody GoogleSignInRequest request) {
        gate.requireEnabled(SocialProvider.GOOGLE);
        SocialProfile profile = googleTokenVerifier.verify(request.idToken());
        SocialSignInResponse response = signInService.signIn(profile, ReplayGuardKind.GOOGLE_ID_TOKEN);
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    @Operation(operationId = "socialRegister", summary = "Finish a social sign-up",
            description = "Needs the SIGNUP socialTicket and the registrationTicket of the SMS phone step. Creates "
                    + "the account with no password and signs in. 201; 400 SOCIAL_TICKET_INVALID; 403 "
                    + "SOCIAL_PROVIDER_DISABLED; 409 PHONE_ALREADY_REGISTERED / IDENTITY_IN_USE; 429.")
    @PostMapping("/register")
    public ResponseEntity<ApiResponse<AuthResponse>> register(@Valid @RequestBody SocialRegisterRequest request) {
        AuthResponse auth = registrationService.register(request);
        // B689 (D4): after the account is committed; it never fails the sign-up.
        ProviderEmailAdopter.Adoption adoption =
                providerEmailAdopter.adoptNewAccount(auth.userId(), ProviderEmailAdopter.Mode.SIGNUP);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(adoption.adopted() ? auth.withEmail(adoption.email()) : auth));
    }

    @Operation(operationId = "socialLinkLogin", summary = "Link a provider to an existing account with its password",
            description = "Needs the ACCOUNT_EXISTS socialTicket plus the account's identifier and password "
                    + "(checked exactly like login, shared lockout). 200 AuthResponse; 400 SOCIAL_TICKET_INVALID; "
                    + "401 as login; 403 SOCIAL_PROVIDER_DISABLED; 409 PASSWORD_NOT_SET (the account has no "
                    + "password) / IDENTITY_IN_USE / IDENTITY_ALREADY_LINKED; 429.")
    @PostMapping("/link-login")
    public ResponseEntity<ApiResponse<AuthResponse>> linkLogin(@Valid @RequestBody SocialLinkLoginRequest request,
                                                               HttpServletRequest httpRequest) {
        // AUTH-D27 (e): the lockout counts an IPv6 client per /64, IPv4 per address — the login bucket's key.
        String clientKey = ClientIpResolver.prefixKey(clientIpResolver.resolve(httpRequest));
        return ResponseEntity.ok(ApiResponse.ok(linkLoginService.linkLogin(request, clientKey)));
    }
}
