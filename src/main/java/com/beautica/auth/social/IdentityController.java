package com.beautica.auth.social;

import com.beautica.auth.JwtAuthenticationFilter;
import com.beautica.auth.dto.AuthResponse;
import com.beautica.auth.social.dto.IdentityResponse;
import com.beautica.auth.social.dto.LinkAppleRequest;
import com.beautica.auth.social.dto.LinkIdentityRequest;
import com.beautica.auth.social.dto.UnlinkIdentityRequest;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.ApiResponse;
import com.beautica.common.security.AuthenticationUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * B673 (AUTH-105, AUTH-106) — the signed-in user's sign-in methods. HTTP only; every route acts on the JWT {@code sub}
 * and has no user-id parameter, so one account can never read or change another's identities. Any role. The POSTs
 * are limited per (account, network) (10 / 15 min) in BookingRateLimitFilter before this controller.
 */
@RestController
@RequestMapping("/api/v1/users/me/identities")
@RequiredArgsConstructor
@Tag(name = "Sign-in methods", description = "Linked sign-in providers of the signed-in user")
public class IdentityController {

    private final IdentityService identityService;

    @Operation(operationId = "listIdentities", summary = "List my linked sign-in providers",
            description = "200: the caller's identities, each with the MASKED provider email. The password is not "
                    + "listed here: see hasPassword on GET /users/me.")
    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public ApiResponse<List<IdentityResponse>> list(Authentication authentication) {
        return ApiResponse.ok(identityService.list(AuthenticationUtils.userId(authentication)));
    }

    @Operation(operationId = "linkGoogleIdentity", summary = "Link Google to my account",
            description = "Needs idToken (a fresh Google ID token) plus step-up: currentPassword when hasPassword, "
                    + "else reauthToken {provider, token}. 201; 400 data.code SOCIAL_TOKEN_INVALID / "
                    + "CURRENT_PASSWORD_INVALID / REAUTH_INVALID (never 401 for these); 401 = the session ended "
                    + "during the call; 403 SOCIAL_PROVIDER_DISABLED; "
                    + "409 IDENTITY_IN_USE / IDENTITY_ALREADY_LINKED; 429; 503 SOCIAL_PROVIDER_UNAVAILABLE. "
                    + "Sends the security notice; does not end sessions.")
    @PostMapping("/google")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<IdentityResponse>> linkGoogle(
            @Valid @RequestBody LinkIdentityRequest request, Authentication authentication, HttpServletRequest http) {
        IdentityResponse linked = identityService.linkGoogle(
                AuthenticationUtils.userId(authentication), tokenIssuedAt(http), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(linked));
    }

    @Operation(operationId = "linkAppleIdentity", summary = "Link Apple to my account",
            description = "Needs identityToken, authorizationCode and rawNonce (from POST /auth/social/apple/nonce) plus "
                    + "step-up: currentPassword when hasPassword, else reauthToken {provider, token}. 201; 400 data.code "
                    + "SOCIAL_TOKEN_INVALID / CURRENT_PASSWORD_INVALID / REAUTH_INVALID (never 401 for these); 401 = "
                    + "the session ended during the call; 403 SOCIAL_PROVIDER_DISABLED; 409 IDENTITY_IN_USE / IDENTITY_ALREADY_LINKED; 429; 503. Sends the "
                    + "security notice; does not end sessions.")
    @PostMapping("/apple")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<IdentityResponse>> linkApple(
            @Valid @RequestBody LinkAppleRequest request, Authentication authentication, HttpServletRequest http) {
        IdentityResponse linked = identityService.linkApple(
                AuthenticationUtils.userId(authentication), tokenIssuedAt(http), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(linked));
    }

    @Operation(operationId = "unlinkIdentity", summary = "Unlink a sign-in provider",
            description = "Needs step-up: currentPassword when hasPassword, else reauthToken. Ends EVERY session of the "
                    + "account and returns a fresh AuthResponse for the calling device. 200; 400 data.code "
                    + "CURRENT_PASSWORD_INVALID / REAUTH_INVALID; 401 = the session ended during the call; 404 IDENTITY_NOT_FOUND (or an unknown provider "
                    + "value); 409 LAST_SIGN_IN_METHOD; 429. Allowed while the provider is switched off.")
    @PostMapping("/{provider}/unlink")
    @PreAuthorize("isAuthenticated()")
    public ApiResponse<AuthResponse> unlink(@Parameter(schema = @Schema(type = "string", allowableValues = {"GOOGLE", "APPLE"}))
                                            @PathVariable("provider") String provider,
                                            @Valid @RequestBody UnlinkIdentityRequest request,
                                            Authentication authentication, HttpServletRequest http) {
        return ApiResponse.ok(identityService.unlink(
                AuthenticationUtils.userId(authentication), tokenIssuedAt(http), provider,
                request));
    }

    /** B689 (D23): set by the JWT filter; a request without it is refused. */
    private static Instant tokenIssuedAt(HttpServletRequest http) {
        if (!(http.getAttribute(JwtAuthenticationFilter.TOKEN_ISSUED_AT_ATTRIBUTE) instanceof Instant issuedAt)) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "Unauthorized");
        }
        return issuedAt;
    }
}
