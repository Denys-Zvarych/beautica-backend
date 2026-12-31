package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.booking.enums.BookingStatus;
import com.beautica.common.security.PhoneHasher;
import com.beautica.config.TelegramAccountProperties;
import com.beautica.config.TelegramProperties;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.telegram.link.TelegramLinkStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 772 (D17, D18) — whether one message may still go out. The same rules run at prepare time and again right
 * before the send, on the result of ONE query.
 */
@Component
@RequiredArgsConstructor
public class TelegramAccountSendRules {

    /** D18 — an older row is dropped. */
    static final Duration MAX_AGE = Duration.ofMinutes(60);

    private final TelegramAccountLinkRepository linkRepository;
    private final TelegramProperties properties;
    private final TelegramAccountProperties accountProperties;
    private final PhoneHasher phoneHasher;

    /** Why a message is not sent; {@link #name()} in lower case is the D21 counter result. */
    enum Skip { SKIPPED_READ, SKIPPED_LINK, SKIPPED_ROLE, SKIPPED_STALE, SKIPPED_ACCESS }

    /**
     * @param expectedChat the chat the message was prepared for, {@code null} at prepare time
     * @return empty when the message may be sent
     */
    Optional<Skip> skip(TelegramAccountLinkRepository.DeliveryFacts facts, Long expectedChat, Instant now) {
        InAppNotificationType type = InAppNotificationType.valueOf(facts.getType());
        if (facts.getAlreadyRead()) {
            return Optional.of(Skip.SKIPPED_READ);
        }
        if (!TelegramAccountEvents.allows(type, Role.valueOf(facts.getRole()))) {
            return Optional.of(Skip.SKIPPED_ROLE);
        }
        if (!linkMatches(facts, expectedChat)) {
            return Optional.of(Skip.SKIPPED_LINK);
        }
        if (!accountProperties.allows(Role.valueOf(facts.getRole()))) {
            return Optional.of(Skip.SKIPPED_ROLE);
        }
        boolean late = Duration.between(facts.getCreatedAt(), now).compareTo(MAX_AGE) > 0
                || facts.getCreatedAt().isBefore(facts.getLinkedAt());
        boolean reminderNotDue = type == InAppNotificationType.BOOKING_REMINDER
                && (!BookingStatus.CONFIRMED.name().equals(facts.getBookingStatus())
                || facts.getStartsAt() == null || !facts.getStartsAt().isAfter(now));
        return late || reminderNotDue ? Optional.of(Skip.SKIPPED_STALE) : Optional.empty();
    }

    /** D2 + unchanged chat, in one query; for the D9 confirmation, which has no feed row. */
    boolean worksInChat(UUID userId, long chatId) {
        return workingState(userId, chatId);
    }

    /** D23 {@code linked}: the link is ACTIVE and the phone matches, whatever the role or channel setting (D23). */
    public boolean linked(UUID userId) {
        return linkRepository.findLinkState(userId).filter(state -> stateMatches(state, null)).isPresent();
    }

    /** D2 in one query, whatever chat the link points at. */
    public boolean works(UUID userId) {
        return workingState(userId, null);
    }

    private boolean workingState(UUID userId, Long expectedChat) {
        return linkRepository.findLinkState(userId)
                .filter(state -> linkMatches(state, expectedChat))
                .filter(state -> accountProperties.allows(Role.valueOf(state.getRole())))
                .isPresent();
    }

    private boolean linkMatches(TelegramAccountLinkRepository.LinkState state, Long expectedChat) {
        return properties.enabled() && stateMatches(state, expectedChat);
    }

    private boolean stateMatches(TelegramAccountLinkRepository.LinkState state, Long expectedChat) {
        return state.getChatId() != null
                && TelegramLinkStatus.ACTIVE.name().equals(state.getLinkStatus())
                && (expectedChat == null || expectedChat.equals(state.getChatId()))
                && state.getActive()
                && state.getVerifiedPhone() != null
                && MessageDigest.isEqual(phoneHasher.hash(state.getVerifiedPhone()).hash(), state.getPhoneHash());
    }
}
