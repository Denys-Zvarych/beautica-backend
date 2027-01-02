package com.beautica.notification.telegram.webhook;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.WatchState;
import com.beautica.config.TelegramMode;
import com.beautica.config.TelegramProperties;
import com.beautica.notification.telegram.TelegramWebhookInfoClient;
import com.beautica.notification.telegram.TelegramWebhookInfoClient.Answer;
import com.beautica.notification.telegram.TelegramWebhookInfoClient.WebhookInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Phase 789 D3 (REL-40) — asks Telegram every {@code app.telegram.webhook-monitor.interval} whether it can deliver to
 * our webhook (a wrong secret, a wrong address or a certificate problem). The webhook is public, so wrong calls to it
 * are not counted. Two checks in a row with updates waiting and a delivery error no older than one interval raise one
 * ERROR {@code telegram / webhook_failing}, then at most one per 6 h. Only while Telegram is on and live. A failed
 * check is skipped: it changes nothing about the count. It is an ERROR {@code op=webhook_info} at most once per 6 h,
 * a WARN in between.
 */
@Component
public class TelegramWebhookMonitor {

    static final int BAD_CHECKS_TO_ALARM = 2;
    static final Duration COOLDOWN = Duration.ofHours(6);
    private static final String COOLDOWN_ROW = "telegram-alarm:webhook_failing";
    private static final String CALL_COOLDOWN_ROW = "telegram-alarm:webhook_info";
    private static final Logger log = LoggerFactory.getLogger(TelegramWebhookMonitor.class);

    /** {@code null} while Telegram is off or captured: nothing is asked. */
    private final TelegramWebhookInfoClient client;
    private final WatchState watchState;
    private final Clock clock;
    private final Duration interval;
    private int badChecks;

    public TelegramWebhookMonitor(TelegramProperties properties, WatchState watchState, Clock clock,
                                  @Value("${app.telegram.webhook-monitor.interval:PT15M}") Duration interval) {
        // Its own read-only client: the messenger bean may be wrapped (staging) and offers sending only.
        this.client = properties.enabled() && properties.mode() == TelegramMode.LIVE
                ? new TelegramWebhookInfoClient(properties) : null;
        this.watchState = watchState;
        this.clock = clock;
        this.interval = interval;
    }

    @Scheduled(initialDelayString = "${app.telegram.webhook-monitor.interval:PT15M}",
            fixedDelayString = "${app.telegram.webhook-monitor.interval:PT15M}")
    public void check() {
        if (client == null) {
            return;
        }
        Answer answer = client.read();
        if (answer.failure() == null) {
            judge(answer.info());
        } else {
            report(answer.failure());
        }
    }

    private void report(ExternalCallFailure failure) {
        Instant now = clock.instant();
        watchState.submit(() -> {
            if (watchState.claimAlert(CALL_COOLDOWN_ROW, now, COOLDOWN)) {
                failure.log(log);
            } else {
                log.warn("event=telegram_webhook_info outcome=failed reason={} http={}",
                        ExternalCallFailure.reasonToken(failure.reason()),
                        failure.http() == null ? ExternalCallFailure.NONE : failure.http());
            }
        });
    }

    private void judge(WebhookInfo info) {
        Instant now = clock.instant();
        boolean bad = info.pendingUpdates() > 0 && info.lastErrorAt() != null
                && !info.lastErrorAt().isBefore(now.minus(interval));
        badChecks = bad ? badChecks + 1 : 0;
        if (badChecks < BAD_CHECKS_TO_ALARM) {
            return;
        }
        watchState.submit(() -> {
            if (watchState.claimAlert(COOLDOWN_ROW, now, COOLDOWN)) {
                alarm(info);
            }
        });
    }

    private static void alarm(WebhookInfo info) {
        ExternalCallFailure failure = ExternalCallFailure.of("telegram", "webhook").reason("webhook_failing")
                .detail("pending=" + info.pendingUpdates());
        if (info.lastErrorStatus() != null) {
            failure = failure.http(info.lastErrorStatus());
        }
        failure.log(log);
    }
}
