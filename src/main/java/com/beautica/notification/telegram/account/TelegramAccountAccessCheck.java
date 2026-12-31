package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.notification.inapp.dto.NotificationResponse;
import com.beautica.notification.inapp.entity.InAppNotification;
import com.beautica.notification.inapp.repository.InAppNotificationRepository;
import com.beautica.notification.inapp.service.NotificationViewAssembler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Phase 772 (D26) — a provider's access is asked from the assembler once more, right before the send, for this one row.
 * Its own read-only transaction: it runs on the executor thread, where no session is open. Part of
 * {@link TelegramAccountDispatcher}.
 */
final class TelegramAccountAccessCheck {

    private final InAppNotificationRepository feedRepository;
    private final NotificationViewAssembler assembler;
    private final TransactionTemplate readOnly;

    TelegramAccountAccessCheck(InAppNotificationRepository feedRepository, NotificationViewAssembler assembler,
                               PlatformTransactionManager transactionManager) {
        this.feedRepository = feedRepository;
        this.assembler = assembler;
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
        this.readOnly.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Empty = still allowed; a client always is. */
    Optional<TelegramAccountSendRules.Skip> skip(TelegramAccountLinkRepository.DeliveryFacts facts) {
        Role role = Role.valueOf(facts.getRole());
        if (role == Role.CLIENT) {
            return Optional.empty();
        }
        return readOnly.execute(status -> {
            List<InAppNotification> rows =
                    feedRepository.findAllForPushDispatch(List.of(facts.getNotificationId()));
            if (rows.isEmpty()) {
                return Optional.of(TelegramAccountSendRules.Skip.SKIPPED_LINK);
            }
            NotificationResponse view = assembler
                    .assembleForRecipients(rows, Map.of(facts.getUserId(), role))
                    .get(facts.getNotificationId());
            return view == null || view.params() == null
                    ? Optional.of(TelegramAccountSendRules.Skip.SKIPPED_ACCESS)
                    : Optional.empty();
        });
    }
}
