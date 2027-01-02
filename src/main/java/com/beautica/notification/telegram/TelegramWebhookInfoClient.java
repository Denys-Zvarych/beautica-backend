package com.beautica.notification.telegram;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.TelegramProperties;
import com.beautica.notification.mail.BrevoRestClients;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase 789 D3 — read-only {@code getWebhookInfo}; it cannot send. Same transport rules and token handling as
 * {@link TelegramBotApiClient}. It logs nothing: a failure comes back as the line to log, and the caller decides how
 * often it is an ERROR.
 */
public class TelegramWebhookInfoClient {

    private static final String SERVICE = "telegram";
    private static final String OP = "webhook_info";
    /** The one part of Telegram's {@code last_error_message} that is ever taken over: the status our webhook gave. */
    private static final Pattern WEBHOOK_STATUS = Pattern.compile("from the webhook: ([1-5][0-9]{2})(?![0-9])");

    /**
     * What {@code getWebhookInfo} says, without its text and without the address.
     *
     * @param lastErrorAt     {@code null} when Telegram reports no delivery error
     * @param lastErrorStatus HTTP status of that error, {@code null} when it was not an HTTP answer
     */
    public record WebhookInfo(long pendingUpdates, Instant lastErrorAt, Integer lastErrorStatus) {
    }

    /** Exactly one of the two is set. */
    public record Answer(WebhookInfo info, ExternalCallFailure failure) {
    }

    private final RestClient restClient;
    private final String webhookInfoPath;

    public TelegramWebhookInfoClient(TelegramProperties properties) {
        if (!TelegramProperties.BOT_TOKEN.matcher(properties.botToken()).matches()) {
            throw new IllegalStateException("TelegramWebhookInfoClient requires a well-formed app.telegram.bot-token");
        }
        this.restClient = BrevoRestClients.build(RestClient.builder(), properties.apiBaseUrl(),
                BrevoRestClients.httpClient("app.telegram connect timeout", TelegramBotApiClient.CONNECT_TIMEOUT),
                "app.telegram read timeout", TelegramBotApiClient.READ_TIMEOUT);
        // Literal path, as in the send client: a URI variable would encode the ':' of the token.
        this.webhookInfoPath = "/bot" + properties.botToken() + "/getWebhookInfo";
    }

    /** Never throws; a failure carries the status or the class name only, never the exception (its message has the token). */
    public Answer read() {
        try {
            return restClient.get()
                    .uri(webhookInfoPath)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        Optional<byte[]> body = TelegramBotApiClient.readAtMost(response.getBody());
                        return body.isPresent()
                                ? answerOf(status, TelegramBotApiClient.parse(body.get()))
                                : failed(failure().reason(TelegramBotApiClient.OVERSIZED_RESPONSE));
                    });
        } catch (RuntimeException e) {
            return failed(failure().reason(ExternalCallFailure.transportReason(e))
                    .detail(ExternalCallFailure.rootCauseName(e)));
        }
    }

    private static Answer answerOf(int status, JsonNode json) {
        boolean ok = status >= 200 && status < 300 && json != null && json.path("ok").asBoolean(false);
        JsonNode result = ok ? json.path("result") : null;
        if (ok && result.path("pending_update_count").isIntegralNumber()) {
            JsonNode date = result.path("last_error_date");
            Matcher code = WEBHOOK_STATUS.matcher(result.path("last_error_message").asString(""));
            return new Answer(new WebhookInfo(result.path("pending_update_count").asLong(),
                    date.isIntegralNumber() ? Instant.ofEpochSecond(date.asLong()) : null,
                    code.find() ? Integer.valueOf(code.group(1)) : null), null);
        }
        return failed(failure().http(status).reason(ok ? ExternalCallFailure.UNREADABLE_RESPONSE
                : TelegramBotApiClient.failureReason(status, json)));
    }

    private static Answer failed(ExternalCallFailure failure) {
        return new Answer(null, failure);
    }

    private static ExternalCallFailure failure() {
        return ExternalCallFailure.of(SERVICE, OP);
    }
}
