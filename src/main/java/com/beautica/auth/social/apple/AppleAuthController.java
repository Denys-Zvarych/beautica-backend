package com.beautica.auth.social.apple;

import com.beautica.auth.social.SocialProvider;
import com.beautica.auth.social.SocialProviderGate;
import com.beautica.auth.social.apple.dto.AppleNonceResponse;
import com.beautica.auth.social.apple.dto.AppleSignInRequest;
import com.beautica.auth.social.dto.SocialSignInResponse;
import com.beautica.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * B674 (AUTH-109, AUTH-119) — public Sign in with Apple endpoints (iPhone only, AUTH-D33). HTTP only: the flag gate
 * comes FIRST (a disabled Apple is a 403 before any token is verified or any nonce touched), then the service works.
 * Per-IP limits run in {@code AuthRateLimitFilter} before this controller. The register / link-login endpoints are
 * B672's, unchanged: the provider rides on the ticket.
 */
@RestController
@RequestMapping("/api/v1/auth/social/apple")
@Tag(name = "Social sign-in", description = "Sign in with Google or Apple (public)")
public class AppleAuthController {

    private final SocialProviderGate gate;
    private final AppleNonceService nonceService;
    private final AppleSignInService signInService;

    public AppleAuthController(SocialProviderGate gate, AppleNonceService nonceService,
                               AppleSignInService signInService) {
        this.gate = gate;
        this.nonceService = nonceService;
        this.signInService = signInService;
    }

    @Operation(operationId = "appleNonce", summary = "Issue an Apple sign-in nonce",
            description = "200 {nonce, expiresAt}: give Apple sha256-hex(nonce), post the raw nonce back. Single use, "
                    + "10 min. 403 SOCIAL_PROVIDER_DISABLED; 429.")
    @PostMapping("/nonce")
    public ResponseEntity<ApiResponse<AppleNonceResponse>> nonce() {
        gate.requireEnabled(SocialProvider.APPLE);
        AppleNonceService.Issued issued = nonceService.issue();
        return ResponseEntity.ok(ApiResponse.ok(new AppleNonceResponse(issued.nonce(), issued.expiresAt())));
    }

    @Operation(operationId = "appleSignIn", summary = "Continue with Apple",
            description = "Same outcomes as /auth/social/google. 401 SOCIAL_TOKEN_INVALID (bad, stale or replayed "
                    + "token; missing, unknown, expired or reused nonce); 403 SOCIAL_PROVIDER_DISABLED; 503 "
                    + "SOCIAL_PROVIDER_UNAVAILABLE; 429.")
    @PostMapping
    public ResponseEntity<ApiResponse<SocialSignInResponse>> signIn(@Valid @RequestBody AppleSignInRequest request) {
        gate.requireEnabled(SocialProvider.APPLE);
        SocialSignInResponse response = signInService.signIn(request.identityToken(), request.authorizationCode(),
                request.rawNonce(), request.givenName(), request.familyName());
        return ResponseEntity.ok(ApiResponse.ok(response));
    }
}
