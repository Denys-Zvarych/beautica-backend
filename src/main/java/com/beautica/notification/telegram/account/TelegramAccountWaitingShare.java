package com.beautica.notification.telegram.account;

import com.beautica.notification.telegram.link.WaitingAccountShare;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Phase 772 — {@link WaitingAccountShare}: the waiting account share of the chat is deleted (never a question). */
@Component
@RequiredArgsConstructor
class TelegramAccountWaitingShare implements WaitingAccountShare {

    private final TelegramAccountLinkTokenRepository tokenRepository;

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseForChat(long chatId) {
        tokenRepository.deleteWaitingSharesByChat(chatId);
    }
}
