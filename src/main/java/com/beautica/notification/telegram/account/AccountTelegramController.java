package com.beautica.notification.telegram.account;

import com.beautica.common.ApiResponse;
import com.beautica.common.security.AuthenticationUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Phase 772 (D23) — the Telegram switch of the signed-in account, every role. The account is the JWT {@code sub};
 * nothing is read from the request. The per-user limits live in {@code BookingRateLimitFilter}.
 */
@RestController
@RequestMapping("/api/v1/users/me/telegram")
@RequiredArgsConstructor
@Tag(name = "account-telegram", description = "Telegram notifications of the signed-in account")
public class AccountTelegramController {

    private final AccountTelegramService accountTelegramService;

    @Operation(summary = "Whether Telegram can be used and is connected",
            description = "linked stays true while the channel or role is off, so it can still be switched off.")
    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<AccountTelegramStatusResponse>> getMyTelegram(Authentication authentication) {
        return noStore(accountTelegramService.status(AuthenticationUtils.userId(authentication)));
    }

    @Operation(summary = "A fresh Telegram deep link",
            description = "200; 404 when not available; 409 PHONE_NOT_VERIFIED; 409 without a code when busy (repeat); "
                    + "429 (5 per 10 min). url and expiresAt are null when alreadyLinked.")
    @PostMapping("/link-token")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<AccountTelegramLinkResponse>> issueMyTelegramLinkToken(
            Authentication authentication) {
        return noStore(accountTelegramService.issueLink(AuthenticationUtils.userId(authentication)));
    }

    @Operation(summary = "Switch Telegram off",
            description = "204, also when nothing was connected. 409 without a code when busy (repeat); 429.")
    @DeleteMapping
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> switchOffMyTelegram(Authentication authentication) {
        accountTelegramService.switchOff(AuthenticationUtils.userId(authentication));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static <T> ResponseEntity<ApiResponse<T>> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(body));
    }
}
