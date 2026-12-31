package com.beautica.notification.telegram.account;

import com.beautica.notification.telegram.link.TelegramLinkStatus;
import com.beautica.user.security.ContactChangeNotifier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Phase 772 — the two steps every linking path shares: the user row locks of D22 and the one write of an account link
 * (D4, D11, D25). Both run inside the caller's transaction.
 */
@Component
@RequiredArgsConstructor
class TelegramAccountLinkWriter {

    /** D22 — Postgres orders uuids byte-wise, which is the order of the string form, not {@link UUID#compareTo}. */
    private static final Comparator<UUID> ID_ORDER = Comparator.comparing(UUID::toString);

    private final TelegramAccountLinkRepository linkRepository;
    private final TelegramAccountLinkTokenRepository tokenRepository;
    private final TelegramAccountDirectory directory;
    private final ContactChangeNotifier contactChangeNotifier;

    /** Locks the user rows in id order; {@code null} ids are ignored, a gone account is missing from the result. */
    Map<UUID, TelegramAccountDirectory.Account> lockInIdOrder(Collection<UUID> ids) {
        TreeSet<UUID> ordered = new TreeSet<>(ID_ORDER);
        ids.stream().filter(Objects::nonNull).forEach(ordered::add);
        Map<UUID, TelegramAccountDirectory.Account> locked = new HashMap<>();
        for (UUID id : ordered) {
            directory.lock(id).ifPresent(account -> locked.put(id, account));
        }
        return locked;
    }

    /**
     * D4 + D11 — a new chat gets the notice in this transaction; the same chat is a silent renewal. D25: every new link
     * deletes the account's open question, in whatever chat it was asked, and the open question of this chat, whoever
     * was asked (ruling 27: the caller has locked that account too).
     */
    AccountProof link(UUID userId, long chatId, byte[] phoneHash, UUID bookingId, Instant now) {
        tokenRepository.deleteQuestions(chatId, userId);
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
}
