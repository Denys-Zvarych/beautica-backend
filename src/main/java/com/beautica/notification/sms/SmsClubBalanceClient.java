package com.beautica.notification.sms;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.SmsClubProperties;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.concurrent.CancellationException;

/**
 * Phase 669 — reads the SMSClub account balance ({@code POST /sms/balance}, same Bearer token as sends).
 *
 * <p>Never throws: every outcome is a {@link BalanceResult}. The parse is tolerant (the provider's documented example
 * is malformed JSON): {@code money} is looked up anywhere under {@code success_request} and may be a string or a
 * number. The token, the URL and the response body are never logged nor put into a result.
 */
@Component
@ConditionalOnProperty(prefix = "beautica.sms", name = "mode", havingValue = "smsclub")
public class SmsClubBalanceClient {

    static final String CAUSE_HTTP = "http";
    static final String CAUSE_TIMEOUT = "timeout";
    static final String CAUSE_IO = "io";
    static final String CAUSE_UNPARSEABLE = "unparseable";
    static final String CAUSE_INTERNAL = "internal";
    static final String CAUSE_UNEXPECTED_CURRENCY = "unexpected_currency";
    private static final String EXPECTED_CURRENCY = "UAH";
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults().build();
    /** R1 — longest money text parsed; longer is rejected before {@code new BigDecimal}. */
    private static final int MAX_MONEY_TEXT_CHARS = 32;
    /** R1 — max integer digits ({@code precision - scale}) of an accepted amount. */
    private static final int MAX_INTEGER_DIGITS = 12;
    /** R1 — max {@code abs(scale)} of an accepted amount (rejects {@code 1e999999999} forms). */
    private static final int MAX_ABS_SCALE = 10;

    /** Outcome of one balance read. */
    public sealed interface BalanceResult permits Ok, Failed {
    }

    /** @param uah the account balance in hryvnia */
    public record Ok(BigDecimal uah) implements BalanceResult {
    }

    /**
     * @param cause one of {@code http|timeout|io|unparseable|unexpected_currency|internal}
     * @param http  the HTTP status when {@code cause} is {@code http}, else {@code null}
     * @param error the unexpected exception when {@code cause} is {@code internal}, else {@code null}
     */
    public record Failed(String cause, Integer http, Throwable error) implements BalanceResult {

        public Failed(String cause, Integer http) {
            this(cause, http, null);
        }
    }

    private final RestClient restClient;
    private final String balanceUrl;
    private final String token;

    public SmsClubBalanceClient(RestClient.Builder restClientBuilder, SmsClubProperties properties) {
        this.restClient = restClientBuilder.clone()
                .requestFactory(SmsClubService.requestFactory(properties)).build();
        this.balanceUrl = properties.getBalanceUrl();
        this.token = properties.getToken();
    }

    public BalanceResult fetch() {
        try {
            String body = restClient.post()
                    .uri(balanceUrl)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body("[]")
                    .retrieve()
                    .body(String.class);
            return parse(body);
        } catch (RestClientResponseException e) {
            return new Failed(CAUSE_HTTP, e.getStatusCode().value());
        } catch (ResourceAccessException e) {
            return new Failed(ExternalCallFailure.TIMEOUT.equals(ExternalCallFailure.transportReason(e))
                    ? CAUSE_TIMEOUT : CAUSE_IO, null);
        } catch (CancellationException e) {
            // The JDK client's read timeout cancels the response future. Spring 6.2.19 JdkClientHttpRequest wraps the
            // resulting CancellationException in an IOException; this catch stays in case one still arrives bare.
            // Only our timeout cancels that future, so it is a timeout, not an internal error.
            return new Failed(CAUSE_TIMEOUT, null);
        } catch (RuntimeException e) {
            return new Failed(CAUSE_INTERNAL, null, e);
        }
    }

    private static BalanceResult parse(String body) {
        if (body == null || body.isBlank()) {
            return new Failed(CAUSE_UNPARSEABLE, null);
        }
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (JacksonException e) {
            return new Failed(CAUSE_UNPARSEABLE, null);
        }
        JsonNode success = root == null ? null : root.get("success_request");
        JsonNode money = success == null ? null : success.findValue("money");
        BigDecimal amount = money == null ? null : amount(money);
        if (amount == null) {
            return new Failed(CAUSE_UNPARSEABLE, null);
        }
        JsonNode currency = success.findValue("currency");
        if (currency != null && !currency.isNull()
                && !EXPECTED_CURRENCY.equals(currency.asString("").strip().toUpperCase(Locale.ROOT))) {
            return new Failed(CAUSE_UNEXPECTED_CURRENCY, null);
        }
        return new Ok(amount);
    }

    /** Bounded parse (R1): an oversized text or an extreme exponent is {@code null}, never a huge BigDecimal. */
    private static BigDecimal amount(JsonNode money) {
        BigDecimal value;
        if (money.isNumber()) {
            try {
                value = money.decimalValue();
            } catch (JacksonException e) {
                // A number too large for a double (1e400) has no decimal value.
                return null;
            }
        } else if (money.isString()) {
            String text = money.asString().strip();
            if (text.length() > MAX_MONEY_TEXT_CHARS) {
                return null;
            }
            try {
                value = new BigDecimal(text);
            } catch (NumberFormatException e) {
                return null;
            }
        } else {
            return null;
        }
        boolean bounded = value.precision() - value.scale() <= MAX_INTEGER_DIGITS
                && Math.abs((long) value.scale()) <= MAX_ABS_SCALE;
        return bounded ? value : null;
    }
}
