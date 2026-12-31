package com.beautica.notification.telegram.account;

import com.beautica.booking.service.GuestBookingDetailsText;
import com.beautica.common.security.ReviewAccountWall;
import com.beautica.config.TelegramProperties;
import com.beautica.notification.telegram.TelegramMessenger;
import com.beautica.notification.telegram.TelegramRecipientGoneException;
import com.beautica.user.AfterCommitHandOff;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

/**
 * Phase 772 (D9) — the confirmation of the booking whose page connected the account, about 2 s after the "connected"
 * reply, and the one message an old chat gets when another chat takes over (D4) or the app switches Telegram off (D24). Both bypass the outbox, so they are
 * best effort, at most once, and the account link is checked right before the confirmation is sent. Not behind the
 * booking-SMS flag; sent through {@link TelegramMessenger}, never the guest router. Logs the result only.
 */
@Slf4j
@Component
public class AccountBookingDetailsSender {

    static final Duration SEND_DELAY = Duration.ofSeconds(2);

    private final GuestBookingDetailsText detailsText;
    private final TelegramAccountLinkService linkService;
    private final TelegramAccountSendRules sendRules;
    private final TelegramMessenger messenger;
    private final TelegramProperties properties;
    private final TaskScheduler taskScheduler;
    private final TaskExecutor sendExecutor;
    private final ReviewAccountWall reviewAccountWall;

    public AccountBookingDetailsSender(GuestBookingDetailsText detailsText,
                                       TelegramAccountLinkService linkService,
                                       TelegramAccountSendRules sendRules,
                                       TelegramMessenger messenger,
                                       TelegramProperties properties,
                                       TaskScheduler taskScheduler,
                                       @Qualifier("telegramDetailsExecutor") TaskExecutor sendExecutor,
                                       ReviewAccountWall reviewAccountWall) {
        this.detailsText = detailsText;
        this.linkService = linkService;
        this.sendRules = sendRules;
        this.messenger = messenger;
        this.properties = properties;
        this.taskScheduler = taskScheduler;
        this.sendExecutor = sendExecutor;
        this.reviewAccountWall = reviewAccountWall;
    }

    /** Call after the link committed. Returns at once, never throws. */
    public void scheduleAfterLink(UUID userId, long chatId, UUID bookingId) {
        if (!properties.enabled()) {
            return;
        }
        try {
            taskScheduler.schedule(() -> handOff(() -> sendConfirmation(userId, chatId, bookingId)),
                    taskScheduler.getClock().instant().plus(SEND_DELAY));
        } catch (RejectedExecutionException e) {
            logResult("DROPPED");
        }
    }

    /**
     * One message to a chat that just lost the account (another chat took over, or "off" in the app). Sent after the
     * caller's commit, best effort: returns at once, never throws.
     */
    public void sendNotice(long oldChatId, String text) {
        AfterCommitHandOff.submit(sendExecutor, () -> {
            if (properties.enabled()) {
                noThrow(() -> deliver(oldChatId, text));
            }
        }, log, "telegram_account_notice");
    }

    void sendConfirmation(UUID userId, long chatId, UUID bookingId) {
        try {
            if (reviewAccountWall.isReviewProviderBooking(bookingId)) {
                logResult("SKIPPED");
                return;
            }
            Optional<String> text = detailsText.renderForAccount(bookingId, userId);
            if (text.isEmpty()) {
                logResult("NOTHING_TO_CONFIRM");
                return;
            }
            // D17: checked after the text is built, right before the send.
            if (!sendRules.worksInChat(userId, chatId)) {
                logResult("SKIPPED");
                return;
            }
            try {
                deliver(chatId, text.get());
            } catch (TelegramRecipientGoneException gone) {
                linkService.markBlocked(userId, chatId);
                logResult("GONE");
            }
        } catch (RuntimeException e) {
            log.warn("event=telegram_account_details result=FAILED cause={}", e.getClass().getSimpleName());
        }
    }

    private void handOff(Runnable task) {
        try {
            sendExecutor.execute(() -> noThrow(task));
        } catch (RejectedExecutionException e) {
            logResult("DROPPED");
        }
    }

    private static void noThrow(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            log.warn("event=telegram_account_details result=FAILED cause={}", e.getClass().getSimpleName());
        }
    }

    private void deliver(long chatId, String text) {
        // D30: not marked; an attached booking has no guest phone, so no guest link can be made from its page.
        messenger.sendWaiting(chatId, text);
        logResult("SENT");
    }

    private static void logResult(String result) {
        log.info("event=telegram_account_details result={}", result);
    }
}
