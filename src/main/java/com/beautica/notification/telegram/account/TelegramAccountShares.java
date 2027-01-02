package com.beautica.notification.telegram.account;

import com.beautica.auth.TokenGenerator;
import com.beautica.notification.telegram.link.ClaimResult;
import com.beautica.notification.telegram.link.TelegramLinkService;
import com.beautica.notification.telegram.link.TelegramLinkTokenRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Phase 772 — the phone share path: the "Start" claim of an account token and the contact share that answers it. Runs
 * inside the transaction of {@link TelegramAccountLinkService}; lock order D22.
 */
@Component
@RequiredArgsConstructor
class TelegramAccountShares {

    private final TelegramAccountLinkRepository linkRepository;
    private final TelegramAccountLinkTokenRepository tokenRepository;
    /** Reused for its per-chat advisory lock only: both kinds of token serialise on the same lock. */
    private final TelegramLinkTokenRepository chatLockRepository;
    private final TelegramLinkService guestLinkService;
    private final TelegramAccountLinkWriter writer;
    private final TelegramAccountEligibility eligibility;
    private final TelegramAccountSendRules sendRules;
    private final TokenGenerator tokenGenerator;
    private final Clock clock;

    AccountClaim claim(String rawToken, long chatId) {
        if (!TelegramAccountLinkService.isWellFormedToken(rawToken)) {
            return AccountClaim.of(ClaimResult.INVALID);
        }
        chatLockRepository.acquireChatClaimLock(chatId);
        byte[] tokenHash = TelegramAccountLinkToken.hash(tokenGenerator, rawToken);
        UUID userId = tokenRepository.findUserIdByTokenHash(tokenHash).orElse(null);
        if (userId == null) {
            return AccountClaim.of(ClaimResult.INVALID);
        }
        List<UUID> users = new ArrayList<>(tokenRepository.findWaitingUserIds(chatId));
        users.add(userId);
        TelegramAccountDirectory.Account account = writer.lockInIdOrder(users).get(userId);
        TelegramAccountLinkToken seen = tokenRepository.findById(tokenHash).orElse(null);
        if (seen == null) {
            return AccountClaim.of(ClaimResult.INVALID);
        }
        if (seen.isFinished()) {
            return AccountClaim.of(seen.isClaimedBy(chatId) && sendRules.worksInChat(userId, chatId)
                    ? ClaimResult.ALREADY_LINKED : ClaimResult.INVALID);
        }
        Instant now = clock.instant();
        boolean claimable = (seen.getClaimedChatId() == null || seen.isClaimedBy(chatId))
                && !seen.isExpired(now) && eligibility.isEligible(account);
        if (!claimable) {
            return AccountClaim.of(ClaimResult.INVALID);
        }
        // D22: the guest rows before the account rows.
        guestLinkService.releaseWaitingClaims(chatId);
        return claimLocked(tokenHash, chatId, now);
    }

    private AccountClaim claimLocked(byte[] tokenHash, long chatId, Instant now) {
        List<TelegramAccountLinkToken> locked = tokenRepository.lockClaimRows(tokenHash, chatId);
        TelegramAccountLinkToken token = locked.stream()
                .filter(t -> MessageDigest.isEqual(t.getTokenHash(), tokenHash)).findFirst().orElse(null);
        if (token == null || token.isFinished() || (token.getClaimedChatId() != null && !token.isClaimedBy(chatId))) {
            return AccountClaim.of(ClaimResult.INVALID);
        }
        locked.stream().filter(t -> t != token && !t.isFinished()).forEach(TelegramAccountLinkToken::release);
        token.claim(chatId, now);
        return new AccountClaim(ClaimResult.CLAIMED, token.getBookingId() == null);
    }

    /** Empty chat (no waiting account token) is the caller's question; this answers for {@code userId}'s share. */
    AccountProof prove(long chatId, String contactPhone, UUID userId) {
        UUID chatOwner = linkRepository.findUserIdByChatId(chatId).orElse(null);
        // Ruling 27: the link deletes the chat's question, so the asked account is locked too, before any token row.
        UUID asked = tokenRepository.findQuestionUserId(chatId).orElse(null);
        Map<UUID, TelegramAccountDirectory.Account> locked =
                writer.lockInIdOrder(Arrays.asList(userId, chatOwner, asked));
        TelegramAccountDirectory.Account account = locked.get(userId);
        TelegramAccountLinkToken token = tokenRepository.lockWaiting(chatId)
                .filter(t -> t.getUserId().equals(userId)).orElse(null);
        if (token == null) {
            return AccountProof.of(AccountProof.Result.NO_PENDING);
        }
        Instant now = clock.instant();
        if (token.isExpired(now) || !eligibility.isEligible(account)) {
            tokenRepository.delete(token);
            return AccountProof.of(AccountProof.Result.INVALID);
        }
        byte[] currentHash = eligibility.phoneHash(account.verifiedPhone());
        byte[] contactHash = guestLinkService.hashContactPhone(contactPhone);
        if (contactHash == null || !MessageDigest.isEqual(currentHash, contactHash)) {
            tokenRepository.delete(token);
            return new AccountProof(AccountProof.Result.MISMATCH, null, token.getBookingId(), null);
        }
        token.finish(now);
        return writer.link(userId, chatId, currentHash, token.getBookingId(), now);
    }
}
