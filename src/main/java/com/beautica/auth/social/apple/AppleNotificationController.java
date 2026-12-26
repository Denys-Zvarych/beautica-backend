package com.beautica.auth.social.apple;

import com.beautica.auth.social.apple.dto.AppleNotificationRequest;
import com.beautica.common.exception.NotFoundException;
import com.beautica.config.SocialAuthProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * B674 (D8, D9, AUTH-110) — Apple's server-to-server notification endpoint. Public (Apple holds no session); the
 * signed JWT is the credential. It answers whenever Apple is CONFIGURED ({@code team-id} set), whatever the
 * {@code enabled} switch says, so a kill switch never drops Apple's events; unconfigured it is a 404.
 */
@RestController
@RequestMapping("/api/v1/auth/apple/notifications")
@Tag(name = "Social sign-in", description = "Sign in with Google or Apple (public)")
public class AppleNotificationController {

    private final SocialAuthProperties properties;
    private final AppleNotificationService service;

    public AppleNotificationController(SocialAuthProperties properties, AppleNotificationService service) {
        this.properties = properties;
        this.service = service;
    }

    @Operation(operationId = "appleNotification", summary = "Apple server-to-server notification",
            description = "Body {payload: <JWT>}. 200 (also for an unknown account, an unknown type or an already "
                    + "processed event); 400 on a malformed or badly signed payload; 404 when Apple is not configured; "
                    + "429; 503 when Apple's keys are unreachable.")
    @PostMapping
    public ResponseEntity<Void> receive(@Valid @RequestBody AppleNotificationRequest request) {
        if (!properties.apple().configured()) {
            throw new NotFoundException("Not found");
        }
        service.process(request.payload());
        return ResponseEntity.ok().build();
    }
}
