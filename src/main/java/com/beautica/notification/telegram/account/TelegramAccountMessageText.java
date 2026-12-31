package com.beautica.notification.telegram.account;

import com.beautica.common.util.SchemeGuard;
import com.beautica.notification.inapp.dto.NotificationResponse;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.inapp.push.PushCopy;
import com.beautica.notification.telegram.TelegramEntityGuard;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

/** Phase 772 (D15, D26) — the text of one feed row's Telegram message; part of {@link TelegramAccountDispatcher}. */
final class TelegramAccountMessageText {

    private final Clock clock;
    private final String frontendBaseUrl;

    TelegramAccountMessageText(Clock clock, String frontendBaseUrl) {
        this.clock = clock;
        this.frontendBaseUrl = frontendBaseUrl;
    }

    /** Empty = data is missing, so nothing is sent. */
    Optional<String> render(InAppNotificationType type, boolean client, NotificationResponse view) {
        if (view == null || view.params() == null) {
            return Optional.empty();
        }
        Optional<String> body = client ? clientBody(type, view) : PushCopy.providerLine(type, view.params());
        // D15: a client's link for every message about one service; a visit row has no booking id of its own.
        // D26: never a link for a provider, the address opens only for clients.
        return body.map(line -> text(PushCopy.title(type, client), TelegramEntityGuard.defuse(line),
                client && view.params().serviceCount() == 1 ? view.target().bookingId() : null));
    }

    private Optional<String> clientBody(InAppNotificationType type, NotificationResponse view) {
        String body = PushCopy.body(type, true, view.params(), clock);
        return PushCopy.isGenericBody(body) ? Optional.empty() : Optional.of(body);
    }

    private String text(String title, String body, UUID bookingId) {
        String message = title + "\n" + body;
        return bookingId == null || !SchemeGuard.isAllowedScheme(frontendBaseUrl)
                ? message
                : message + "\n" + frontendBaseUrl + "/bookings/" + bookingId;
    }
}
