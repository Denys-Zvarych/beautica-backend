package com.beautica.notification.telegram.account;

import com.beautica.notification.telegram.link.TelegramLinkRepository;
import com.beautica.notification.telegram.link.TelegramLinkStatus;
import com.beautica.notification.telegram.link.TelegramLinkTokenRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

/**
 * Phase 772 (D25) — the tap «Так, надсилати»: the one update that uses an open question. Runs inside the transaction of
 * {@link TelegramAccountLinkService}; chat lock → account and owner of the chat's link in id order → question.
 */
@Component
@RequiredArgsConstructor
class TelegramAccountQuestions {

    private final TelegramAccountLinkRepository linkRepository;
    private final TelegramAccountLinkTokenRepository tokenRepository;
    private final TelegramLinkTokenRepository chatLockRepository;
    private final TelegramLinkRepository guestLinkRepository;
    private final TelegramAccountLinkWriter writer;
    private final TelegramAccountEligibility eligibility;
    private final TelegramAccountSendRules sendRules;
    private final Clock clock;

    /** Every tap that finds a question deletes it; anything that does not hold links nothing. */
    TelegramAccountLinkService.QuestionAnswer confirm(long chatId) {
        chatLockRepository.acquireChatClaimLock(chatId);
        UUID asked = tokenRepository.findQuestionUserId(chatId).orElse(null);
        UUID ownerBefore = linkRepository.findUserIdByChatId(chatId).orElse(null);
        Map<UUID, TelegramAccountDirectory.Account> locked =
                writer.lockInIdOrder(Arrays.asList(asked, ownerBefore));
        TelegramAccountLinkToken question = tokenRepository.lockQuestion(chatId)
                .filter(token -> token.getUserId().equals(asked)).orElse(null);
        UUID owner = linkRepository.findUserIdByChatId(chatId).orElse(null);
        if (question != null) {
            tokenRepository.deleteByTokenHash(question.getTokenHash());
            Instant now = clock.instant();
            TelegramAccountDirectory.Account account = locked.get(asked);
            if (owner == null && holds(question, account, chatId, now)) {
                writer.link(asked, chatId, question.getQuestionPhoneHash(), null, now);
                return TelegramAccountLinkService.QuestionAnswer.LINKED;
            }
        }
        return owner != null && sendRules.worksInChat(owner, chatId)
                ? TelegramAccountLinkService.QuestionAnswer.CONNECTED
                : TelegramAccountLinkService.QuestionAnswer.HELP;
    }

    /** Everything that was true when asking, checked again; the caller has checked that the chat is free. */
    private boolean holds(TelegramAccountLinkToken question, TelegramAccountDirectory.Account account, long chatId,
                          Instant now) {
        if (!eligibility.questionSwitchedOn() || question.isExpired(now) || !eligibility.isClientEligible(account)
                || !TelegramGuestToAccountOffer.isProofFresh(question.getQuestionPhoneProvedAt(), now)
                // Any status: an old owner's chat must not replace the link the new owner made in the settings.
                || linkRepository.existsById(account.userId())) {
            return false;
        }
        byte[] currentHash = eligibility.phoneHash(account.verifiedPhone());
        if (!MessageDigest.isEqual(currentHash, question.getQuestionPhoneHash())) {
            return false;
        }
        // The guest link of the phone may be gone (the weekly orphan job); if it exists it must still be this chat's.
        boolean movedOrBlocked = guestLinkRepository.findChatLinkByPhone(currentHash)
                .filter(link -> link.getChatId() != chatId
                        || !TelegramLinkStatus.ACTIVE.name().equals(link.getStatus()))
                .isPresent();
        boolean newerLinkHere = guestLinkRepository.findNewestChatLink(chatId)
                .filter(link -> link.getLinkedAt().isAfter(question.getCreatedAt()))
                .isPresent();
        return !movedOrBlocked && !newerLinkHere;
    }
}
