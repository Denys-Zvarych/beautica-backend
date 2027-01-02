package com.beautica.notification.telegram.account;

import com.beautica.notification.telegram.link.IssuedLink;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/**
 * Phase 772 (D23, D24) — the app settings switch of the signed-in account. Not transactional on purpose: every
 * {@link TelegramAccountLinkService} call is its own transaction, so the chat message of "off" goes out after the
 * commit.
 */
@Service
@RequiredArgsConstructor
public class AccountTelegramService {

    /** D24 — the one message the chat gets. */
    static final String SWITCHED_OFF_MESSAGE = "Telegram-сповіщення вимкнено в застосунку Beautica.";

    private final TelegramAccountLinkService linkService;
    private final AccountBookingDetailsSender sender;

    public AccountTelegramStatusResponse status(UUID userId) {
        AccountTelegramState state = linkService.stateFor(userId);
        return new AccountTelegramStatusResponse(state.available(), state.linked());
    }

    public AccountTelegramLinkResponse issueLink(UUID userId) {
        Optional<IssuedLink> link = linkService.issueForSettings(userId);
        return link.map(issued -> new AccountTelegramLinkResponse(issued.url(), issued.expiresAt(), false))
                .orElseGet(AccountTelegramLinkResponse::linkedAlready);
    }

    public void switchOff(UUID userId) {
        linkService.switchOff(userId).ifPresent(chatId -> sender.sendNotice(chatId, SWITCHED_OFF_MESSAGE));
    }
}
