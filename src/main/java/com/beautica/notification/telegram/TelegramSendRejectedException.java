package com.beautica.notification.telegram;

/**
 * Phase 772 (D21) — a send refused by a rate limit: the own gate (no request was made) or Telegram's 429. A
 * {@link TelegramDeliveryException} (callers fall back exactly as before), typed apart so it is counted as
 * {@code rejected} instead of {@code transient}.
 */
public class TelegramSendRejectedException extends TelegramDeliveryException {

    public TelegramSendRejectedException(String message) {
        super(message);
    }
}
