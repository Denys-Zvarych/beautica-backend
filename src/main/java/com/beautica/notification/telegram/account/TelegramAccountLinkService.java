package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.auth.TokenGenerator;
import com.beautica.booking.dto.GuestVisitItem;
import com.beautica.booking.enums.BookingSource;
import com.beautica.booking.enums.BookingStatus;
import com.beautica.booking.service.GuestCancelTokenResolver;
import com.beautica.common.exception.IdentityException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.security.PhoneHasher;
import com.beautica.common.security.ReviewAccountWall;
import com.beautica.config.TelegramAccountProperties;
import com.beautica.config.TelegramProperties;
import com.beautica.notification.telegram.link.ClaimResult;
import com.beautica.notification.telegram.link.IssuedLink;
import com.beautica.notification.telegram.link.TelegramLinkService;
import com.beautica.notification.telegram.link.TelegramLinkStatus;
import com.beautica.notification.telegram.link.TelegramLinkTokenRepository;
import com.beautica.notification.telegram.link.dto.TelegramAvailability;
import com.beautica.user.security.ContactChangeNotifier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Phase 772 — the lifecycle of the one Telegram link of an account: offer, issue, claim, prove, off.
 *
 * <p><b>Lock order (D22), always:</b> chat advisory lock (the guest claim's seed) → user rows
 * {@code FOR NO KEY UPDATE} in id order → token (guest before account) → link; 3 s {@code lock_timeout}.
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
    /** D22 — Postgres orders uuids byte-wise, which is the order of the string form, not {@link UUID#compareTo}. */
    private static final Comparator<UUID> ID_ORDER = Comparator.comparing(UUID::toString);
    private static final String DEEP_LINK = "https://t.me/%s?start=%s";

    private final TelegramAccountLinkRepository linkRepository;
    private final TelegramAccountLinkTokenRepository tokenRepository;
    /** Reused for its per-chat advisory lock only: both kinds of token serialise on the same lock. */
    private final TelegramLinkTokenRepository chatLockRepository;
    private final TelegramLinkService guestLinkService;
    private final TelegramAccountDirectory directory;
    private final GuestCancelTokenResolver visitResolver;
    private final ContactChangeNotifier contactChangeNotifier;
    private final ReviewAccountWall reviewAccountWall;
    private final PhoneHasher phoneHasher;
    private final TokenGenerator tokenGenerator;
    private final TelegramProperties properties;
    private final TelegramAccountProperties accountProperties;
    private final TelegramAccountSendRules sendRules;
    private final PlatformTransactionManager transactionManager;
    private final Clock clock;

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
        Instant now = clock.instant();
        return visitResolver.resolveVisitByHash(cancelTokenHash).stream()
                .filter(item -> item.source() == BookingSource.LINK && item.clientId() != null)
                .filter(item -> item.status() == BookingStatus.CONFIRMED && item.startsAt().toInstant().isAfter(now))
                .findFirst()
                .filter(item -> isOfferedTo(item.clientId(), item.bookingId()))
                .map(item -> new OfferedPage(item.clientId(), item.bookingId()));
    }

    /**
     * The {@code telegram} block of a just-created attached booking (D6). Read after the booking committed, in one
     * read-only transaction; a read failure hides the button, never fails the create.
     */
    public TelegramAvailability availability(UUID userId, UUID bookingId) {
        TransactionTemplate readOnly = new TransactionTemplate(transactionManager);
        readOnly.setReadOnly(true);
        try {
            return readOnly.execute(status -> isOfferedTo(userId, bookingId)
                    ? new TelegramAvailability(true, sendRules.works(userId))
                    : TelegramAvailability.UNAVAILABLE);
        } catch (DataAccessException | TransactionException e) {
            log.warn("event=telegram_account op=availability result=READ_FAILED cause={}",
                    e.getClass().getSimpleName());
            return TelegramAvailability.UNAVAILABLE;
        }
    }

    /** D3 — a fresh {@code acc_} deep link for the booking page. Empty when no longer offered. */
    @Transactional
    public Optional<IssuedLink> issueForBookingPage(OfferedPage page) {
        TelegramAccountDirectory.Account account = directory.lock(page.userId()).orElse(null);
        if (!channelOn() || !isClientEligible(account)) {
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
        tokenRepository.save(TelegramAccountLinkToken.issue(hashToken(rawToken), userId, bookingId, now, expiresAt));
        log.info("event=telegram_account op=issue result=ISSUED");
        return new IssuedLink(DEEP_LINK.formatted(properties.botUsername(), rawToken), expiresAt);
    }

    /** D23 — {@code available}: channel on, the caller's role on, not a review account. */
    @Transactional(readOnly = true)
    public AccountTelegramState stateFor(UUID userId) {
        boolean available = isAvailableTo(directory.find(userId).orElse(null));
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
        if (!isAvailableTo(account) || !account.active()) {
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
        if (!isWellFormedToken(startToken)) {
            return false;
        }
        // The token by its key first: an unknown or unused one costs no visit lookup.
        TelegramAccountLinkToken token = tokenRepository.findById(hashToken(startToken))
                .filter(TelegramAccountLinkToken::isFinished).orElse(null);
        return token != null && belongsTo(token, visitResolver.resolveVisitByHash(cancelTokenHash))
                && sendRules.worksInChat(token.getUserId(), token.getClaimedChatId());
    }

    @Transactional
    public AccountClaim claim(String rawToken, long chatId) {
        AccountClaim claim = doClaim(rawToken, chatId);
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
                : prove(chatId, contactPhone, waiting.get(0));
        log.info("event=telegram_account op=prove result={}", proof.result());
        return Optional.of(proof);
    }

    /** D12 {@code /stop} — the chat's account link and its tokens. {@code true} when a link was removed. */
    @Transactional
    public boolean stopChat(long chatId) {
        chatLockRepository.acquireChatClaimLock(chatId);
        TreeSet<UUID> users = orderedIds(tokenRepository.findUserIdsByClaimedChat(chatId));
        linkRepository.findUserIdByChatId(chatId).ifPresent(users::add);
        if (users.isEmpty()) {
            return false;
        }
        users.forEach(directory::lock);
        tokenRepository.deleteByClaimedChat(chatId);
        return linkRepository.deleteByChat(chatId) > 0;
    }

    /**
     * D12 — the bot was blocked: the link turns BLOCKED (only a new link and a new share connect again), the chat's
     * waiting token and open question go; other tokens stay.
     */
    @Transactional
    public void markBlocked(long chatId) {
        chatLockRepository.acquireChatClaimLock(chatId);
        blockChat(chatId, linkRepository.findUserIdByChatId(chatId));
    }

    /**
     * A 403 on a send to {@code chatId}; blocks only while the account still points at that chat. Commits on its own,
     * for after-commit and executor callers.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markBlocked(UUID userId, long chatId) {
        chatLockRepository.acquireChatClaimLock(chatId);
        Optional<UUID> owner = linkRepository.findUserIdByChatId(chatId);
        if (owner.filter(userId::equals).isPresent()) {
            blockChat(chatId, owner);
        }
    }

    /** Under the chat lock, D22 order: users → token → link. */
    private void blockChat(long chatId, Optional<UUID> owner) {
        // Every claimed token, so the account of an open question is locked before its row is deleted.
        TreeSet<UUID> users = orderedIds(tokenRepository.findUserIdsByClaimedChat(chatId));
        owner.ifPresent(users::add);
        users.forEach(directory::lock);
        tokenRepository.deleteWaitingByChat(chatId);
        owner.ifPresent(userId -> linkRepository.block(userId, chatId, clock.instant()));
    }

    /** D12 — phone change: link and tokens of the account, inside the changing transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void removeForUser(UUID userId) {
        tokenRepository.deleteByUser(userId);
        linkRepository.deleteByUser(userId);
    }

    private static TreeSet<UUID> orderedIds(Collection<UUID> ids) {
        TreeSet<UUID> ordered = new TreeSet<>(ID_ORDER);
        ordered.addAll(ids);
        return ordered;
    }

    private AccountClaim doClaim(String rawToken, long chatId) {
        if (!isWellFormedToken(rawToken)) {
            return AccountClaim.of(ClaimResult.INVALID);
        }
        chatLockRepository.acquireChatClaimLock(chatId);
        byte[] tokenHash = hashToken(rawToken);
        UUID userId = tokenRepository.findUserIdByTokenHash(tokenHash).orElse(null);
        if (userId == null) {
            return AccountClaim.of(ClaimResult.INVALID);
        }
        TreeSet<UUID> users = orderedIds(tokenRepository.findWaitingUserIds(chatId));
        users.add(userId);
        TelegramAccountDirectory.Account account = null;
        for (UUID id : users) {
            Optional<TelegramAccountDirectory.Account> locked = directory.lock(id);
            if (id.equals(userId)) {
                account = locked.orElse(null);
            }
        }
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
                && !seen.isExpired(now) && isEligible(account);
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

    private AccountProof prove(long chatId, String contactPhone, UUID userId) {
        UUID chatOwner = linkRepository.findUserIdByChatId(chatId).orElse(null);
        TreeSet<UUID> users = orderedIds(List.of(userId));
        if (chatOwner != null) {
            users.add(chatOwner);
        }
        TelegramAccountDirectory.Account account = null;
        for (UUID id : users) {
            Optional<TelegramAccountDirectory.Account> locked = directory.lock(id);
            if (id.equals(userId)) {
                account = locked.orElse(null);
            }
        }
        TelegramAccountLinkToken token = tokenRepository.lockWaiting(chatId)
                .filter(t -> t.getUserId().equals(userId)).orElse(null);
        if (token == null) {
            return AccountProof.of(AccountProof.Result.NO_PENDING);
        }
        Instant now = clock.instant();
        if (token.isExpired(now) || !isEligible(account)) {
            tokenRepository.delete(token);
            return AccountProof.of(AccountProof.Result.INVALID);
        }
        byte[] currentHash = phoneHash(account.verifiedPhone());
        byte[] contactHash = guestLinkService.hashContactPhone(contactPhone);
        if (contactHash == null || !MessageDigest.isEqual(currentHash, contactHash)) {
            tokenRepository.delete(token);
            return new AccountProof(AccountProof.Result.MISMATCH, null, token.getBookingId(), null);
        }
        token.finish(now);
        return link(userId, chatId, currentHash, token.getBookingId(), now);
    }

    /** D4 + D11 — a new chat gets the notice in this transaction; the same chat is a silent renewal. */
    private AccountProof link(UUID userId, long chatId, byte[] phoneHash, UUID bookingId, Instant now) {
        Long previousChat = null;
        Long replacedChat = null;
        UUID otherAccount = null;
        for (TelegramAccountLink existing : linkRepository.lockByUserOrChat(userId, chatId)) {
            if (existing.getUserId().equals(userId)) {
                previousChat = existing.getChatId();
                if (existing.getChatId() != chatId && existing.getStatus() == TelegramLinkStatus.ACTIVE) {
                    replacedChat = existing.getChatId();
                }
            } else {
                otherAccount = existing.getUserId();
            }
        }
        if (otherAccount != null) {
            linkRepository.deleteByUser(otherAccount);
        }
        linkRepository.upsert(userId, phoneHash, chatId, now);
        if (!Objects.equals(previousChat, chatId)) {
            contactChangeNotifier.telegramLinked(userId);
        }
        return new AccountProof(AccountProof.Result.LINKED, userId, bookingId, replacedChat);
    }

    private boolean isOfferedTo(UUID userId, UUID bookingId) {
        return channelOn()
                && accountProperties.allows(Role.CLIENT)
                && isClientEligible(directory.find(userId).orElse(null))
                && !reviewAccountWall.isReviewProviderBooking(bookingId);
    }

    private boolean isAvailableTo(TelegramAccountDirectory.Account account) {
        return channelOn() && account != null && !account.reviewAccount() && accountProperties.allows(account.role());
    }

    private boolean isClientEligible(TelegramAccountDirectory.Account account) {
        return isEligible(account) && account.role() == Role.CLIENT;
    }

    private boolean isEligible(TelegramAccountDirectory.Account account) {
        return account != null && account.active() && account.verifiedPhone() != null && !account.reviewAccount()
                && accountProperties.allows(account.role());
    }

    private boolean channelOn() {
        return properties.enabled() && !properties.botUsername().isEmpty();
    }

    private static boolean belongsTo(TelegramAccountLinkToken token, Collection<GuestVisitItem> visit) {
        return visit.stream().anyMatch(item -> item.source() == BookingSource.LINK
                && token.getUserId().equals(item.clientId())
                && item.bookingId().equals(token.getBookingId()));
    }

    private byte[] phoneHash(String phoneE164) {
        return phoneHasher.hash(phoneE164).hash();
    }

    private byte[] hashToken(String rawToken) {
        return HexFormat.of().parseHex(tokenGenerator.hash(rawToken));
    }
}
