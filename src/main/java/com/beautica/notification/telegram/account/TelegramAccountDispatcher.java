package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.common.util.SchemeGuard;
import com.beautica.notification.inapp.dto.NotificationResponse;
import com.beautica.notification.inapp.entity.InAppNotification;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.inapp.push.PushCopy;
import com.beautica.notification.inapp.repository.InAppNotificationRepository;
import com.beautica.notification.inapp.service.NotificationViewAssembler;
import com.beautica.notification.telegram.TelegramDeliveryException;
import com.beautica.notification.telegram.TelegramEntityGuard;
import com.beautica.notification.telegram.TelegramMessenger;
import com.beautica.notification.telegram.TelegramNotAllowListedException;
import com.beautica.notification.telegram.TelegramRecipientGoneException;
import com.beautica.notification.telegram.TelegramSendRejectedException;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 772 (D15–D21) — the {@code INAPP_TELEGRAM} entries of one drain batch; the Telegram twin of
 * {@code InAppPushDispatcher}. {@link #prepare} builds the texts with a statement count independent of the number of
 * rows; {@link #dispatch} hands one to the executor, which checks again right before the send. At most once: nothing is
 * repeated after the hand-off. Logs and metrics carry type and result only.
 */
@Slf4j
@Component
public class TelegramAccountDispatcher {

    static final String METRIC = "beautica.telegram_account";

    private final TelegramAccountLinkRepository linkRepository;
    private final TelegramAccountSendRules rules;
    private final TelegramAccountLinkService linkService;
    private final InAppNotificationRepository feedRepository;
    private final NotificationViewAssembler assembler;
    private final TelegramMessenger messenger;
    private final TaskExecutor executor;
    private final TransactionTemplate accessCheck;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final String frontendBaseUrl;

    public TelegramAccountDispatcher(TelegramAccountLinkRepository linkRepository,
                                     TelegramAccountSendRules rules,
                                     TelegramAccountLinkService linkService,
                                     InAppNotificationRepository feedRepository,
                                     NotificationViewAssembler assembler,
                                     TelegramMessenger messenger,
                                     @Qualifier("telegramAccountExecutor") TaskExecutor executor,
                                     PlatformTransactionManager transactionManager,
                                     MeterRegistry meterRegistry,
                                     Clock clock,
                                     @Value("${app.frontend.base-url}") String frontendBaseUrl) {
        this.linkRepository = linkRepository;
        this.rules = rules;
        this.linkService = linkService;
        this.feedRepository = feedRepository;
        this.assembler = assembler;
        this.messenger = messenger;
        this.executor = executor;
        this.accessCheck = new TransactionTemplate(transactionManager);
        this.accessCheck.setReadOnly(true);
        this.accessCheck.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.meterRegistry = meterRegistry;
        this.clock = clock;
        this.frontendBaseUrl = frontendBaseUrl;
    }

    /** One ready message. */
    public record Plan(UUID notificationId, UUID userId, long chatId, String type, String text) {

        /** No chat id, user id or text in a log line. */
        @Override
        public String toString() {
            return "Plan[type=" + type + "]";
        }
    }

    /** Keyed by feed row id; an id absent from the map is a skip. */
    @Transactional(readOnly = true)
    public Map<UUID, Plan> prepare(Collection<UUID> notificationIds) {
        if (notificationIds.isEmpty()) {
            return Map.of();
        }
        Instant now = clock.instant();
        Map<UUID, TelegramAccountLinkRepository.DeliveryFacts> eligible = new LinkedHashMap<>();
        for (TelegramAccountLinkRepository.DeliveryFacts facts : linkRepository.findDeliveryFacts(notificationIds)) {
            rules.skip(facts, null, now).ifPresentOrElse(
                    skip -> count(facts.getType(), skip),
                    () -> eligible.put(facts.getNotificationId(), facts));
        }
        if (eligible.isEmpty()) {
            return Map.of();
        }
        List<InAppNotification> rows = feedRepository.findAllForPushDispatch(eligible.keySet());
        Map<UUID, Role> roles = new LinkedHashMap<>();
        eligible.values().forEach(facts -> roles.put(facts.getUserId(), Role.valueOf(facts.getRole())));
        Map<UUID, NotificationResponse> views = assembler.assembleForRecipients(rows, roles);
        Map<UUID, Plan> plans = new LinkedHashMap<>();
        for (InAppNotification row : rows) {
            TelegramAccountLinkRepository.DeliveryFacts facts = eligible.get(row.getId());
            Role role = roles.get(facts.getUserId());
            plan(row, facts, role, views.get(row.getId()))
                    .ifPresent(plan -> plans.put(row.getId(), plan));
        }
        return plans;
    }

    /** Empty = not sent, and counted. */
    private Optional<Plan> plan(InAppNotification row, TelegramAccountLinkRepository.DeliveryFacts facts, Role role,
                                NotificationResponse view) {
        boolean client = role == Role.CLIENT;
        if (!client && lostAccess(view)) {
            count(facts.getType(), TelegramAccountSendRules.Skip.SKIPPED_ACCESS);
            return Optional.empty();
        }
        Optional<String> body = view == null || view.params() == null ? Optional.empty()
                : client ? clientBody(row.getType(), view) : PushCopy.providerLine(row.getType(), view.params());
        if (body.isEmpty()) {
            // D17: missing data is never sent as a generic text.
            count(facts.getType(), TelegramAccountSendRules.Skip.SKIPPED_STALE);
            return Optional.empty();
        }
        // D15: a client's link for every message about one service; a visit row has no booking id of its own.
        // D26: never a link for a provider, the address opens only for clients.
        UUID linkBookingId = client && view.params().serviceCount() == 1 ? view.target().bookingId() : null;
        return Optional.of(new Plan(row.getId(), facts.getUserId(), facts.getChatId(), facts.getType(),
                text(PushCopy.title(row.getType(), client), TelegramEntityGuard.defuse(body.get()), linkBookingId)));
    }

    private Optional<String> clientBody(InAppNotificationType type, NotificationResponse view) {
        String body = PushCopy.body(type, true, view.params(), clock);
        return PushCopy.isGenericBody(body) ? Optional.empty() : Optional.of(body);
    }

    /** The assembler returns no params for a recipient who may no longer see the booking. */
    private static boolean lostAccess(NotificationResponse view) {
        return view != null && view.params() == null;
    }

    /**
     * Hands one message to the Telegram executor. No DB access on the caller thread.
     *
     * @throws org.springframework.core.task.TaskRejectedException when the executor is full
     */
    public void dispatch(Plan plan) {
        executor.execute(() -> deliver(plan));
    }

    private void deliver(Plan plan) {
        try {
            if (!mayStillSend(plan)) {
                return;
            }
        } catch (RuntimeException e) {
            // D17: an error in the check means not sent.
            log.warn("event=telegram_account_send result=CHECK_FAILED cause={}", e.getClass().getSimpleName());
            count(plan.type(), TelegramAccountSendRules.Skip.SKIPPED_LINK);
            return;
        }
        try {
            messenger.sendWaiting(plan.chatId(), plan.text());
            count(plan.type(), "sent");
        } catch (TelegramRecipientGoneException e) {
            count(plan.type(), "gone");
            block(plan);
        } catch (TelegramNotAllowListedException e) {
            count(plan.type(), "not_allow_listed");
        } catch (TelegramSendRejectedException e) {
            count(plan.type(), "rejected");
        } catch (TelegramDeliveryException e) {
            count(plan.type(), "transient");
        } catch (RuntimeException e) {
            log.warn("event=telegram_account_send result=FAILED cause={}", e.getClass().getSimpleName());
            count(plan.type(), "transient");
        }
    }

    private boolean mayStillSend(Plan plan) {
        List<TelegramAccountLinkRepository.DeliveryFacts> facts =
                linkRepository.findDeliveryFacts(List.of(plan.notificationId()));
        if (facts.isEmpty()) {
            // The feed row is gone (account deleted, purged).
            count(plan.type(), TelegramAccountSendRules.Skip.SKIPPED_LINK);
            return false;
        }
        var skip = rules.skip(facts.get(0), plan.chatId(), clock.instant())
                .or(() -> accessSkip(facts.get(0)));
        skip.ifPresent(reason -> count(plan.type(), reason));
        return skip.isEmpty();
    }

    /**
     * D26 — a provider's access is asked from the assembler once more, for this one row. Its own read-only
     * transaction: this runs on the executor thread, where no session is open.
     */
    private Optional<TelegramAccountSendRules.Skip> accessSkip(TelegramAccountLinkRepository.DeliveryFacts facts) {
        Role role = Role.valueOf(facts.getRole());
        if (role == Role.CLIENT) {
            return Optional.empty();
        }
        return accessCheck.execute(status -> {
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

    private void block(Plan plan) {
        try {
            linkService.markBlocked(plan.userId(), plan.chatId());
        } catch (RuntimeException e) {
            log.warn("event=telegram_account_send result=BLOCK_FAILED cause={}", e.getClass().getSimpleName());
        }
    }

    private String text(String title, String body, UUID bookingId) {
        String message = title + "\n" + body;
        return bookingId == null || !SchemeGuard.isAllowedScheme(frontendBaseUrl)
                ? message
                : message + "\n" + frontendBaseUrl + "/bookings/" + bookingId;
    }

    private void count(String type, TelegramAccountSendRules.Skip skip) {
        count(type, skip.name().toLowerCase(Locale.ROOT));
    }

    private void count(String type, String result) {
        meterRegistry.counter(METRIC, "type", type, "result", result).increment();
        log.debug("event=telegram_account_send type={} result={}", type, result);
    }
}
