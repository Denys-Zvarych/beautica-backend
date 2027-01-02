package com.beautica.notification.telegram.account;

import com.beautica.auth.TokenGenerator;
import com.beautica.common.exception.IdentityException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.config.TelegramProperties;
import com.beautica.notification.telegram.link.ClaimResult;
import com.beautica.notification.telegram.link.IssuedLink;
import com.beautica.notification.telegram.link.TelegramLinkStatus;
import com.beautica.notification.telegram.link.TelegramLinkTokenRepository;
import com.beautica.notification.telegram.link.dto.TelegramAvailability;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Phase 772 — the lifecycle of the one Telegram link of an account: offer, issue, claim, prove, off.
 *
 * <p><b>Lock order (D22), always:</b> chat advisory lock (the guest claim's seed) → user rows
 * {@code FOR NO KEY UPDATE} in id order → token (guest before account) → link; 3 s {@code lock_timeout}.
 *
 * <p>This class owns the transactions and the account's own side (offer, issue, state, app switch). The chat's side
 * runs in the same transaction: {@link TelegramAccountShares} (claim, share), {@link TelegramAccountQuestions} (the
 * tap of D25), {@link TelegramAccountOff} ({@code /stop}, block).
 *
 * <p><b>Logging.</b> Operation and result only: never a phone, a chat id, a token or a user id.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TelegramAccountLinkService {

    /** Start-token prefix, so the bot knows the kind. */
    public static final String TOKEN_PREFIX = "acc_";
    /** D3 — live tokens per account and place (booking page / app settings). */
    static final int MAX_LIVE_TOKENS_PER_PLACE = 5;
    private static final Pattern TOKEN_SHAPE = Pattern.compile("^acc_[A-Za-z0-9_-]{43}$");
    private static final int GUEST_TOKEN_LENGTH = 43;
    private static final String DEEP_LINK = "https://t.me/%s?start=%s";

    private final TelegramAccountLinkRepository linkRepository;
    private final TelegramAccountLinkTokenRepository tokenRepository;
    private final TelegramAccountPages pages;
    private final TelegramAccountShares shares;
    private final TelegramAccountQuestions questions;
    private final TelegramAccountOff chatOff;
    private final TelegramAccountEligibility eligibility;
    /** Reused for its per-chat advisory lock only: both kinds of token serialise on the same lock. */
    private final TelegramLinkTokenRepository chatLockRepository;
    private final TelegramAccountDirectory directory;
    private final TokenGenerator tokenGenerator;
    private final TelegramProperties properties;
    private final TelegramAccountSendRules sendRules;
    private final Clock clock;

    /** What a tap on the bot question is answered with: {@code CONNECTED} = this chat already has the link. */
    public enum QuestionAnswer { LINKED, CONNECTED, HELP }

    /** A booking page that may offer the button (D5). */
    public record OfferedPage(UUID userId, UUID bookingId) {

        @Override
        public String toString() {
            return "OfferedPage[]";
        }
    }

    public static boolean isWellFormedToken(String rawToken) {
        return rawToken != null && TOKEN_SHAPE.matcher(rawToken).matches();
    }

    public static boolean isAccountToken(String startParameter) {
        // A guest token (43 characters) may itself start with the prefix; any other length, a cut-off link included,
        // is an account token.
        return startParameter != null && startParameter.startsWith(TOKEN_PREFIX)
                && startParameter.length() != GUEST_TOKEN_LENGTH;
    }

    /** D5 — the page behind the cancel-token hash, when its account can be offered the button. */
    @Transactional(readOnly = true)
    public Optional<OfferedPage> offeredPage(String cancelTokenHash) {
        return pages.offered(cancelTokenHash);
    }

    /** The {@code telegram} block of a just-created attached booking (D6); never fails the create. */
    public TelegramAvailability availability(UUID userId, UUID bookingId) {
        return pages.availability(userId, bookingId);
    }

    /** D3 — a fresh {@code acc_} deep link for the booking page. Empty when no longer offered. */
    @Transactional
    public Optional<IssuedLink> issueForBookingPage(OfferedPage page) {
        TelegramAccountDirectory.Account account = directory.lock(page.userId()).orElse(null);
        if (!eligibility.channelOn() || !eligibility.isClientEligible(account)) {
            return Optional.empty();
        }
        return Optional.of(newLink(account.userId(), page.bookingId()));
    }

    /** Under the user row lock. {@code bookingId} {@code null} = the app settings, with its own five (D3). */
    private IssuedLink newLink(UUID userId, UUID bookingId) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.linkTokenTtl());
        String rawToken = TOKEN_PREFIX + tokenGenerator.generateToken();
        tokenRepository.deleteLiveBeyondNewest(userId, bookingId == null, now, MAX_LIVE_TOKENS_PER_PLACE - 1);
        tokenRepository.save(TelegramAccountLinkToken.issue(
                TelegramAccountLinkToken.hash(tokenGenerator, rawToken), userId, bookingId, now, expiresAt));
        log.info("event=telegram_account op=issue result=ISSUED");
        return new IssuedLink(DEEP_LINK.formatted(properties.botUsername(), rawToken), expiresAt);
    }

    /** D23 — {@code available}: channel on, the caller's role on, not a review account. */
    @Transactional(readOnly = true)
    public AccountTelegramState stateFor(UUID userId) {
        boolean available = eligibility.isAvailableTo(directory.find(userId).orElse(null));
        return new AccountTelegramState(available, sendRules.linked(userId));
    }

    /**
     * D23 — a fresh deep link for the app settings, in the answer order: 404 when not available, 409
     * {@code PHONE_NOT_VERIFIED} (always), empty when the link already works (no token row). The row lock is the 3 s
     * one of D22.
     */
    @Transactional
    public Optional<IssuedLink> issueForSettings(UUID userId) {
        TelegramAccountDirectory.Account account = directory.lock(userId).orElse(null);
        if (!eligibility.isAvailableTo(account) || !account.active()) {
            throw new NotFoundException("Telegram is not available");
        }
        if (account.verifiedPhone() == null) {
            throw new IdentityException(IdentityException.Code.PHONE_NOT_VERIFIED);
        }
        if (sendRules.works(userId)) {
            log.info("event=telegram_account op=issue result=ALREADY_LINKED");
            return Optional.empty();
        }
        return Optional.of(newLink(userId, null));
    }

    /**
     * D24 — the app's "off": the link and every token of the account, under the user row lock taken BEFORE the state
     * is read (no chat lock, as for a phone change). A guest link of the phone stays.
     *
     * @return the chat to tell, only when the removed link was ACTIVE
     */
    @Transactional
    public Optional<Long> switchOff(UUID userId) {
        directory.lock(userId);
        Optional<Long> activeChat = linkRepository.findLinkState(userId)
                .filter(state -> TelegramLinkStatus.ACTIVE.name().equals(state.getLinkStatus()))
                .map(TelegramAccountLinkRepository.LinkState::getChatId);
        removeForUser(userId);
        log.info("event=telegram_account op=switch_off result=OFF");
        return activeChat;
    }

    /**
     * D6 {@code status} — {@code true} only when this {@code startToken} was used to connect, belongs to the account
     * and to one of the visit's bookings, and the link works in the chat that used it.
     */
    @Transactional(readOnly = true)
    public boolean connectedThroughPage(String cancelTokenHash, String startToken) {
        return pages.connectedThrough(cancelTokenHash, startToken);
    }

    @Transactional
    public AccountClaim claim(String rawToken, long chatId) {
        AccountClaim claim = shares.claim(rawToken, chatId);
        log.info("event=telegram_account op=claim result={}", claim.result());
        return claim;
    }

    /**
     * A contact share. Empty when this chat has no waiting account token (the guest flow then answers it). The link,
     * the finished token and the security notice (D11) commit together.
     */
    @Transactional
    public Optional<AccountProof> proveContact(long chatId, String contactPhone, Long contactUserId, long fromId) {
        chatLockRepository.acquireChatClaimLock(chatId);
        List<UUID> waiting = tokenRepository.findWaitingUserIds(chatId);
        if (waiting.isEmpty()) {
            return Optional.empty();
        }
        AccountProof proof = contactUserId == null || contactUserId != fromId || chatId != fromId
                ? AccountProof.of(AccountProof.Result.NOT_OWN_CONTACT)
                : shares.prove(chatId, contactPhone, waiting.get(0));
        log.info("event=telegram_account op=prove result={}", proof.result());
        return Optional.of(proof);
    }

    /** D25 — the tap on «Так, надсилати» in the private chat {@code chatId}. */
    @Transactional
    public QuestionAnswer confirmQuestion(long chatId) {
        QuestionAnswer answer = questions.confirm(chatId);
        log.info("event=telegram_account op=question result={}", answer);
        return answer;
    }

    /** D12 {@code /stop} — the chat's account link and its tokens. {@code true} when a link was removed. */
    @Transactional
    public boolean stopChat(long chatId) {
        return chatOff.stop(chatId);
    }

    /**
     * D12 — the bot was blocked: the link turns BLOCKED (only a new link and a new share connect again), the chat's
     * waiting token and open question go; other tokens stay.
     */
    @Transactional
    public void markBlocked(long chatId) {
        chatOff.blocked(chatId);
    }

    /**
     * A 403 on a send to {@code chatId}; blocks only while the account still points at that chat. Commits on its own,
     * for after-commit and executor callers.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markBlocked(UUID userId, long chatId) {
        chatOff.refused(userId, chatId);
    }

    /** D12 — phone change: link and tokens of the account, inside the changing transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void removeForUser(UUID userId) {
        tokenRepository.deleteByUser(userId);
        linkRepository.deleteByUser(userId);
    }
}
