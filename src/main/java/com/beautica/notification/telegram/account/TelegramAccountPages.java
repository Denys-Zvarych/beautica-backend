package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.auth.TokenGenerator;
import com.beautica.booking.dto.GuestVisitItem;
import com.beautica.booking.enums.BookingSource;
import com.beautica.booking.enums.BookingStatus;
import com.beautica.booking.service.GuestCancelTokenResolver;
import com.beautica.common.security.ReviewAccountWall;
import com.beautica.config.TelegramAccountProperties;
import com.beautica.notification.telegram.link.dto.TelegramAvailability;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 772 (D5, D6) — what a booking page may see and do. The reads of {@link TelegramAccountLinkService}, which owns
 * the transactions.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class TelegramAccountPages {

    private final TelegramAccountLinkTokenRepository tokenRepository;
    private final TelegramAccountDirectory directory;
    private final GuestCancelTokenResolver visitResolver;
    private final ReviewAccountWall reviewAccountWall;
    private final TelegramAccountEligibility eligibility;
    private final TelegramAccountProperties accountProperties;
    private final TelegramAccountSendRules sendRules;
    private final TokenGenerator tokenGenerator;
    private final PlatformTransactionManager transactionManager;
    private final Clock clock;

    Optional<TelegramAccountLinkService.OfferedPage> offered(String cancelTokenHash) {
        Instant now = clock.instant();
        return visitResolver.resolveVisitByHash(cancelTokenHash).stream()
                .filter(item -> item.source() == BookingSource.LINK && item.clientId() != null)
                .filter(item -> item.status() == BookingStatus.CONFIRMED && item.startsAt().toInstant().isAfter(now))
                .findFirst()
                .filter(item -> isOfferedTo(item.clientId(), item.bookingId()))
                .map(item -> new TelegramAccountLinkService.OfferedPage(item.clientId(), item.bookingId()));
    }

    /** Read after the booking committed, in one read-only transaction; a read failure hides the button. */
    TelegramAvailability availability(UUID userId, UUID bookingId) {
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

    boolean connectedThrough(String cancelTokenHash, String startToken) {
        if (!TelegramAccountLinkService.isWellFormedToken(startToken)) {
            return false;
        }
        // The token by its key first: an unknown or unused one costs no visit lookup.
        TelegramAccountLinkToken token = tokenRepository
                .findById(TelegramAccountLinkToken.hash(tokenGenerator, startToken))
                .filter(TelegramAccountLinkToken::isFinished).orElse(null);
        return token != null && belongsTo(token, visitResolver.resolveVisitByHash(cancelTokenHash))
                && sendRules.worksInChat(token.getUserId(), token.getClaimedChatId());
    }

    private boolean isOfferedTo(UUID userId, UUID bookingId) {
        return eligibility.channelOn()
                && accountProperties.allows(Role.CLIENT)
                && eligibility.isClientEligible(directory.find(userId).orElse(null))
                && !reviewAccountWall.isReviewProviderBooking(bookingId);
    }

    private static boolean belongsTo(TelegramAccountLinkToken token, Collection<GuestVisitItem> visit) {
        return visit.stream().anyMatch(item -> item.source() == BookingSource.LINK
                && token.getUserId().equals(item.clientId())
                && item.bookingId().equals(token.getBookingId()));
    }
}
