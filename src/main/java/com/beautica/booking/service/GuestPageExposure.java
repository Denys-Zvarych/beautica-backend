package com.beautica.booking.service;

import com.beautica.booking.domain.CancelTokenHasher;
import com.beautica.booking.domain.GuestCancelToken;
import com.beautica.booking.repository.BookingRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * Phase 772 (D30) — records that the address of a guest page is about to leave to a Telegram chat, so that page can
 * never prove the number again. Called before the send; a failure propagates and the caller sends nothing to Telegram.
 * Never logs the token or the text.
 */
@Component
public class GuestPageExposure {

    private final BookingRepository bookingRepository;
    private final TransactionTemplate ownTransaction;

    public GuestPageExposure(BookingRepository bookingRepository, PlatformTransactionManager transactionManager) {
        this.bookingRepository = bookingRepository;
        this.ownTransaction = new TransactionTemplate(transactionManager);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** No address in the text (a review invite) = no transaction at all. */
    public void markSentToTelegram(String text) {
        List<GuestCancelToken> tokens = GuestCancelUrlBuilder.tokensIn(text);
        if (tokens.isEmpty()) {
            return;
        }
        ownTransaction.executeWithoutResult(status -> tokens.forEach(
                token -> bookingRepository.markGuestPageSentToTelegram(CancelTokenHasher.hash(token))));
    }
}
