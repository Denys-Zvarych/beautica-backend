package com.beautica.notification.telegram;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.TelegramProperties;
import com.beautica.notification.mail.BrevoRestClients;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

/**
 * Live Bot API {@link TelegramMessenger} (Phase 404, D2–D5): {@code POST {apiBaseUrl}/bot<token>/sendMessage} with
 * {@code {chat_id, text, link_preview_options:{is_disabled:true}}} — plain text, no {@code parse_mode}, so template
 * values never need escaping.
 *
 * <h2>Transport (D3)</h2>
 * Built through {@link BrevoRestClients} — the same rules as {@code TurbosmsService}: JDK client named explicitly
 * (never the test-only Apache HC5, which retries 429/503), HTTP/1.1 pinned, redirects never followed, connect 2 s /
 * read 4 s so the router's SMS fallback is fast. No retry: a failure is reported once and the router moves on. At most
 * {@value #MAX_RESPONSE_BYTES} bytes of a response are read; a larger body is a transient failure.
 *
 * <h2>Token never leaves this class (D5)</h2>
 * The token sits in the URL path, so the {@link RestClient} starts from a bare {@link RestClient#builder()}: none of
 * Boot's customizers (Sentry's span interceptor records the URL), no observation registry (its {@code http.url}
 * key value is the full URL), no logging interceptor. Exceptions carry status + Telegram {@code description} only
 * and chain no cause (Spring's I/O exception message embeds the URL). Log lines are exactly
 * {@code event=telegram_send outcome=<ok|gone|transient> status=<http|none>} — never chat id, never text.
 *
 * <h2>Failures are ERROR (phase 441)</h2>
 * A failed request — non-2xx, {@code ok:false}, timeout / I/O, an oversized or unreadable answer — additionally logs
 * ONE {@link ExternalCallFailure} ERROR line ({@code service=telegram}) with the capped {@code description} as
 * {@code detail}; the {@code event=telegram_send outcome=transient} WARN line stays as before. The exception is NEVER attached (its message embeds the URL, i.e. the token); the root cause
 * class name is the {@code detail} instead. Kept non-ERROR: {@code outcome=gone} (403 / chat not found — the guest
 * blocked the bot; routine, the router marks the link blocked and falls back to SMS) and a {@link TelegramSendGate}
 * refusal (no request was made).
 *
 * <h2>Before any request (D4 + audit)</h2>
 * {@link TelegramSendGate}: per-chat 429 back-off, 30-per-second-window global rate limit, {@value TelegramSendGate#MAX_CONCURRENT_SENDS}
 * concurrent requests. A refusal is {@link TelegramDeliveryException} with no HTTP call.
 *
 * <p>Not a {@code @Component}: registered by {@code config/TelegramConfig} only when enabled + live.
 */
@Slf4j
public class TelegramBotApiClient implements TelegramMessenger {

    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    public static final Duration READ_TIMEOUT = Duration.ofSeconds(4);
    /** Phase 408 audit-fix — longest {@link #sendWaiting} admission wait: concurrency permit + rate token. */
    public static final Duration MAX_ADMISSION_WAIT =
            TelegramSendGate.ADMISSION_WAIT.plus(TelegramSendGate.ADMISSION_WAIT);
    static final int MAX_DESCRIPTION_CHARS = 200;
    static final int MAX_RESPONSE_BYTES = 16 * 1024;

    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults().build();
    private static final String CHAT_NOT_FOUND = "chat not found";
    private static final String NO_STATUS = "none";
    private static final String SERVICE = "telegram";
    private static final String OP_SEND = "send";
    private static final int TOO_MANY_REQUESTS = 429;
    static final String OVERSIZED_RESPONSE = "oversized_response";
    private static final Pattern CONTROL_CHARS = Pattern.compile("\\p{Cntrl}+");

    private final RestClient restClient;
    /** {@code /bot<token>/sendMessage}, built once; the token is format-checked so it cannot alter the path. */
    private final String sendMessagePath;
    private final TelegramSendGate gate;

    public TelegramBotApiClient(TelegramProperties properties, Clock clock) {
        this(properties, new TelegramSendGate(clock), READ_TIMEOUT);
    }

    /** Test seam: a shorter read timeout and a caller-owned concurrency semaphore. */
    TelegramBotApiClient(TelegramProperties properties, Clock clock, Duration readTimeout, Semaphore inFlight) {
        this(properties, new TelegramSendGate(clock, inFlight), readTimeout);
    }

    private TelegramBotApiClient(TelegramProperties properties, TelegramSendGate gate, Duration readTimeout) {
        if (!TelegramProperties.BOT_TOKEN.matcher(properties.botToken()).matches()) {
            throw new IllegalStateException("TelegramBotApiClient requires a well-formed app.telegram.bot-token");
        }
        this.restClient = BrevoRestClients.build(RestClient.builder(), properties.apiBaseUrl(),
                BrevoRestClients.httpClient("app.telegram connect timeout", CONNECT_TIMEOUT),
                "app.telegram read timeout", readTimeout);
        // Literal path, not a {token} URI variable: strict variable encoding would turn ':' into %3A.
        this.sendMessagePath = "/bot" + properties.botToken() + "/sendMessage";
        this.gate = gate;
    }

    @Override
    public void send(long chatId, String text) {
        send(chatId, text, List.of(), () -> gate.tryAdmit(chatId));
    }

    /** Phase 408 audit-fix — bounded wait at the gate (router callers only, see {@link TelegramMessenger}). */
    @Override
    public void sendWaiting(long chatId, String text) {
        send(chatId, text, List.of(), () -> gate.tryAdmitWaiting(chatId));
    }

    @Override
    public void sendWaiting(long chatId, String text, List<String> buttons) {
        send(chatId, text, buttons, () -> gate.tryAdmitWaiting(chatId));
    }

    private void send(long chatId, String text, List<String> buttons,
                      java.util.function.Supplier<Optional<TelegramSendGate.Refusal>> admit) {
        TelegramMessenger.requireSendable(text);
        Optional<TelegramSendGate.Refusal> refusal = admit.get();
        if (refusal.isPresent()) {
            String cause = refusal.get().name().toLowerCase(Locale.ROOT);
            log.warn("event=telegram_send outcome=transient status={} cause={}", NO_STATUS, cause);
            throw new TelegramSendRejectedException("Telegram send refused before request: " + cause);
        }
        try {
            post(chatId, text, buttons);
        } finally {
            gate.release();
        }
    }

    /** A plain reply keyboard, one button per row; no {@code reply_markup} at all without buttons. */
    private static Map<String, Object> body(long chatId, String text, List<String> buttons) {
        Map<String, Object> body = Map.of(
                "chat_id", chatId,
                "text", text,
                "link_preview_options", Map.of("is_disabled", true));
        if (buttons.isEmpty()) {
            return body;
        }
        Map<String, Object> withKeyboard = new LinkedHashMap<>(body);
        withKeyboard.put("reply_markup", Map.of(
                "keyboard", buttons.stream().map(button -> List.of(Map.of("text", button))).toList(),
                "resize_keyboard", true));
        return withKeyboard;
    }

    private void post(long chatId, String text, List<String> buttons) {
        Map<String, Object> body = body(chatId, text, buttons);
        try {
            restClient.post()
                    .uri(sendMessagePath)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .exchange((request, response) -> {
                        classify(chatId, response.getStatusCode().value(), readBounded(response.getBody()));
                        return null;
                    });
        } catch (TelegramRecipientGoneException | TelegramDeliveryException e) {
            throw e;
        } catch (RuntimeException e) {
            // Timeout / I/O / serialization. Only the simple class name: the message carries the URL (token).
            failure().reason(ExternalCallFailure.transportReason(e)).detail(ExternalCallFailure.rootCauseName(e))
                    .log(log);
            log.warn("event=telegram_send outcome=transient status={} cause={}", NO_STATUS,
                    e.getClass().getSimpleName());
            throw new TelegramDeliveryException("Telegram send failed: " + e.getClass().getSimpleName());
        }
    }

    /** D2 mapping. Returns normally only on a 2xx with {@code ok:true}. */
    private void classify(long chatId, int status, JsonNode json) {
        if (status >= 200 && status < 300 && json != null && json.path("ok").asBoolean(false)) {
            log.info("event=telegram_send outcome=ok status={}", status);
            return;
        }
        String description = description(json);
        if (status == 403 || (status == 400 && description.toLowerCase(Locale.ROOT).contains(CHAT_NOT_FOUND))) {
            log.warn("event=telegram_send outcome=gone status={}", status);
            throw new TelegramRecipientGoneException(
                    "Telegram recipient unreachable: HTTP " + status + " (" + description + ")");
        }
        if (status == TOO_MANY_REQUESTS && json != null) {
            // Per chat (audit cycle 2): Telegram also 429s one chat's own flood limit. Only an integral JSON number
            // counts — "5", 1.5 or garbage is ignored rather than coerced.
            JsonNode retryAfter = json.path("parameters").path("retry_after");
            gate.backOff(chatId, retryAfter.isIntegralNumber() ? retryAfter.bigIntegerValue().longValue() : 0);
        }
        failure().http(status).reason(failureReason(status, json)).detail(description).log(log);
        log.warn("event=telegram_send outcome=transient status={}", status);
        String failed = "Telegram sendMessage failed: HTTP " + status + " (" + description + ")";
        throw status == TOO_MANY_REQUESTS
                ? new TelegramSendRejectedException(failed)
                : new TelegramDeliveryException(failed);
    }

    /** As {@link #parse}; a body over the cap is refused outright as a transient send failure. */
    private static JsonNode readBounded(InputStream body) throws IOException {
        Optional<byte[]> bytes = readAtMost(body);
        if (bytes.isEmpty()) {
            failure().reason(OVERSIZED_RESPONSE).log(log);
            log.warn("event=telegram_send outcome=transient status={} cause={}", NO_STATUS, OVERSIZED_RESPONSE);
            throw new TelegramDeliveryException("Telegram response exceeds " + MAX_RESPONSE_BYTES + " bytes");
        }
        return parse(bytes.get());
    }

    /** At most {@value #MAX_RESPONSE_BYTES} bytes; empty when the body is larger. */
    static Optional<byte[]> readAtMost(InputStream body) throws IOException {
        byte[] bytes = body.readNBytes(MAX_RESPONSE_BYTES + 1);
        return bytes.length > MAX_RESPONSE_BYTES ? Optional.empty() : Optional.of(bytes);
    }

    /** {@code null} when empty or not JSON (a proxy's HTML 502, a 3xx) — the status then decides. */
    static JsonNode parse(byte[] bytes) {
        if (bytes.length == 0) {
            return null;
        }
        try {
            return JSON.readTree(bytes);
        } catch (JacksonException e) {
            return null;
        }
    }

    /** {@code rate_limited}, {@code unreadable_response} / {@code not_ok} for a 2xx, else {@code http_<status>}. */
    static String failureReason(int status, JsonNode json) {
        if (status == TOO_MANY_REQUESTS) {
            return "rate_limited";
        }
        if (status >= 200 && status < 300) {
            return json == null ? ExternalCallFailure.UNREADABLE_RESPONSE : "not_ok";
        }
        return "http_" + status;
    }

    private static ExternalCallFailure failure() {
        return ExternalCallFailure.of(SERVICE, OP_SEND);
    }

    /** Telegram's {@code description}, single-line and capped; {@code "no description"} when absent. */
    private static String description(JsonNode json) {
        String raw = json == null ? "" : json.path("description").asString("");
        String flat = CONTROL_CHARS.matcher(raw).replaceAll(" ").strip();
        if (flat.isEmpty()) {
            return "no description";
        }
        return flat.length() <= MAX_DESCRIPTION_CHARS ? flat : flat.substring(0, MAX_DESCRIPTION_CHARS);
    }
}
