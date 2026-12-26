package com.beautica.notification.sms;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.SmsClubProperties;
import com.beautica.notification.sms.SmsClubBalanceClient.BalanceResult;
import com.beautica.notification.sms.SmsClubBalanceClient.Failed;
import com.beautica.notification.sms.SmsClubBalanceClient.Ok;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Phase 669 (REL-32) — daily SMSClub balance check. Below the threshold it logs ONE
 * {@link ExternalCallFailure} ERROR {@code smsclub / balance_low} (Sentry e-mails the owner); a failed read logs
 * {@code balance_check_failed}. Active only in {@code beautica.sms.mode=smsclub}; never logs the token or a body.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "beautica.sms", name = "mode", havingValue = "smsclub")
public class SmsClubBalanceMonitor {

    private static final String PROVIDER = "smsclub";
    private static final String OP = "balance";
    static final String REASON_LOW = "balance_low";
    static final String REASON_CHECK_FAILED = "balance_check_failed";
    private static final int MONEY_SCALE = 2;

    private final SmsClubBalanceClient client;
    private final SmsClubProperties properties;

    public SmsClubBalanceMonitor(SmsClubBalanceClient client, SmsClubProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    @Scheduled(cron = "${app.sms.smsclub.balance-alert-cron:0 0 9 * * *}", zone = "Europe/Kyiv")
    void check() {
        if (!properties.isBalanceAlertEnabled()) {
            return;
        }
        String token = properties.getToken();
        if (token == null || token.isBlank()) {
            log.warn("sms balance check skipped: no token");
            return;
        }
        evaluate(client.fetch());
    }

    void evaluate(BalanceResult result) {
        switch (result) {
            case Ok ok -> evaluateBalance(ok.uah());
            case Failed failed -> {
                ExternalCallFailure failure = ExternalCallFailure.of(PROVIDER, OP).reason(REASON_CHECK_FAILED);
                if (failed.http() != null) {
                    failure = failure.http(failed.http());
                }
                // R7: ExternalCallFailure.log(log, Throwable) would print the exception message (may carry the URL),
                // so only the simple class name goes into the detail.
                String detail = "cause=" + failed.cause()
                        + (failed.error() == null ? "" : " error=" + failed.error().getClass().getSimpleName());
                failure.detail(detail).log(log);
            }
        }
    }

    private void evaluateBalance(BigDecimal balance) {
        BigDecimal threshold = properties.getBalanceAlertThresholdUah();
        // DOWN, not HALF_UP: 299.995 must never display as "300.00" next to a breached threshold of 300.
        String balanceText = balance.setScale(MONEY_SCALE, RoundingMode.DOWN).toPlainString();
        String thresholdText = threshold.stripTrailingZeros().toPlainString();
        if (balance.compareTo(threshold) < 0) {
            ExternalCallFailure.of(PROVIDER, OP).reason(REASON_LOW)
                    .detail("balance_uah=" + balanceText + " threshold_uah=" + thresholdText).log(log);
        } else {
            log.info("sms balance ok balance_uah={} threshold_uah={}", balanceText, thresholdText);
        }
    }
}
