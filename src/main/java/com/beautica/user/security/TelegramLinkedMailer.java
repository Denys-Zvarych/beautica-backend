package com.beautica.user.security;

import com.beautica.notification.service.EmailNotificationService;
import com.beautica.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Phase 772 (D11) — sends the outbox row {@code TELEGRAM_LINKED_EMAIL}: the confirmed address is read at send, and a
 * delivery failure propagates so the drain worker retries. No confirmed address (any more) is a no-op.
 */
@Component
@RequiredArgsConstructor
public class TelegramLinkedMailer {

    private final UserRepository userRepository;
    private final EmailNotificationService emailNotificationService;

    public void send(UUID userId) {
        userRepository.findConfirmedEmailById(userId)
                .ifPresent(emailNotificationService::sendTelegramLinkedEmail);
    }
}
