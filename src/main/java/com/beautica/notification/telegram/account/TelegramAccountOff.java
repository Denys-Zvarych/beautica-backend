package com.beautica.notification.telegram.account;

import com.beautica.notification.telegram.link.TelegramLinkTokenRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 772 (D12) — the ways off that come from the chat: {@code /stop} and a blocked bot. Runs inside the transaction
 * of {@link TelegramAccountLinkService}; lock order D22.
 */
@Component
@RequiredArgsConstructor
class TelegramAccountOff {

    private final TelegramAccountLinkRepository linkRepository;
    private final TelegramAccountLinkTokenRepository tokenRepository;
    private final TelegramLinkTokenRepository chatLockRepository;
    private final TelegramAccountLinkWriter writer;
    private final Clock clock;

    boolean stop(long chatId) {
        chatLockRepository.acquireChatClaimLock(chatId);
        List<UUID> users = new ArrayList<>(tokenRepository.findUserIdsByClaimedChat(chatId));
        linkRepository.findUserIdByChatId(chatId).ifPresent(users::add);
        if (users.isEmpty()) {
            return false;
        }
        writer.lockInIdOrder(users);
        tokenRepository.deleteByClaimedChat(chatId);
        return linkRepository.deleteByChat(chatId) > 0;
    }

    void blocked(long chatId) {
        chatLockRepository.acquireChatClaimLock(chatId);
        block(chatId, linkRepository.findUserIdByChatId(chatId));
    }

    /** Blocks only while the account still points at that chat. */
    void refused(UUID userId, long chatId) {
        chatLockRepository.acquireChatClaimLock(chatId);
        Optional<UUID> owner = linkRepository.findUserIdByChatId(chatId);
        if (owner.filter(userId::equals).isPresent()) {
            block(chatId, owner);
        }
    }

    /** Under the chat lock, D22 order: users → token → link. */
    private void block(long chatId, Optional<UUID> owner) {
        // Every claimed token, so the account of an open question is locked before its row is deleted.
        List<UUID> users = new ArrayList<>(tokenRepository.findUserIdsByClaimedChat(chatId));
        owner.ifPresent(users::add);
        writer.lockInIdOrder(users);
        tokenRepository.deleteWaitingByChat(chatId);
        owner.ifPresent(userId -> linkRepository.block(userId, chatId, clock.instant()));
    }
}
