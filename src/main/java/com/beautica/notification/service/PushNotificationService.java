package com.beautica.notification.service;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.FirebaseConfig;
import com.beautica.notification.repository.DeviceTokenRepository;
import com.google.firebase.ErrorCode;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.AndroidNotification;
import com.google.firebase.messaging.Aps;
import com.google.firebase.messaging.ApnsConfig;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.Notification;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class PushNotificationService {

    private static final Duration PUSH_TTL = Duration.ofHours(24);
    private static final String TAG_KEY = "notificationId";
    private static final String APNS_PUSH_TYPE_HEADER = "apns-push-type";
    private static final String APNS_PRIORITY_HEADER = "apns-priority";
    private static final String APNS_COLLAPSE_ID_HEADER = "apns-collapse-id";
    private static final String APNS_EXPIRATION_HEADER = "apns-expiration";
    /** APNs rejects a collapse id longer than 64 bytes (BadCollapseId). */
    private static final int APNS_COLLAPSE_ID_MAX_BYTES = 64;
    private static final String APNS_PUSH_TYPE_ALERT = "alert";
    private static final String APNS_PRIORITY_IMMEDIATE = "10";
    private static final String APNS_SOUND_DEFAULT = "default";
    private static final String TYPE_KEY = "type";
    private static final String TOKEN_FIELD = "message.token";
    /** Google's documented answer for a bad token names no field; this sentence is its only sign. Never logged. */
    private static final String BAD_TOKEN_SENTENCE = "The registration token is not a valid FCM registration token";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final FirebaseConfig.FirebaseSender firebaseSender;
    private final DeviceTokenRepository deviceTokenRepository;
    private final Clock clock;

    /**
     * Fans a push out to {@code tokens}, the recipient's active tokens as the outbox drainer
     * batch-loaded them at prepare time (no per-push lookup on the drain thread).
     *
     * <p><b>Ownership re-check (phase 339 audit cycle 2, S4).</b> Those tokens can be stale by the time
     * this {@code @Async} task runs: {@code POST /devices/token} rebinds a token to whoever registers it
     * (shared device, account switch), so the captured list could now point at ANOTHER user's session.
     * Right before sending, ONE query ({@link DeviceTokenRepository#findActiveTokenSummaryByUserId}) on
     * this executor thread — never the drain thread — reads the recipient's CURRENT active tokens, and
     * only captured tokens still in that set are sent to. That query also requires the USER to still be
     * active, so an account deactivated between prepare and send gets no push. If the check itself
     * fails, nothing is sent (fail closed).
     *
     * <p><b>Query bound:</b> exactly one indexed statement per call, i.e. per outbox entry, so a recipient
     * with k rows in one batch costs k identical ownership queries (batch size is capped, and each is an
     * index lookup on {@code idx_device_tokens_user_active}). Deliberately NOT deduplicated: each call is
     * an independent {@code @Async} task for its own outbox entry (individually SENT or re-queued on a
     * rejected hand-off), so sharing one result across them would need cross-task state/ordering for a
     * saving of a few cheap lookups, and a shared snapshot would be staler than a per-send check.
     *
     * <p><b>Delivery guarantee: at-most-once after the executor hand-off (phase 339, D2).</b> Once
     * this {@code @Async} call has been accepted by {@code pushExecutor}, the outbox entry that
     * triggered it is marked {@code SENT}; an FCM failure (or a crash/shutdown with the task still
     * queued) after that point is logged and never retried. The in-app feed row is the source of
     * truth — the push is a best-effort nudge toward it. Only a rejected hand-off (executor
     * saturated) is retried, because the entry is then re-queued before any send was attempted.
     */
    @Async("pushExecutor")
    public void sendToDevices(UUID userId, List<? extends DeviceTokenRepository.DeviceTokenSummary> tokens,
                              String title, String body, Map<String, String> data) {
        Objects.requireNonNull(userId, "userId must not be null");
        deliver(userId, stillOwnedBy(userId, tokens), title, body, data);
    }

    /** The subset of {@code tokens} that is still an ACTIVE token of {@code userId}; empty on failure. */
    private List<? extends DeviceTokenRepository.DeviceTokenSummary> stillOwnedBy(
            UUID userId, List<? extends DeviceTokenRepository.DeviceTokenSummary> tokens) {
        if (tokens.isEmpty()) {
            return tokens;
        }
        try {
            Set<String> current = deviceTokenRepository.findActiveTokenSummaryByUserId(userId).stream()
                    .map(DeviceTokenRepository.DeviceTokenSummary::getToken)
                    .collect(Collectors.toSet());
            List<? extends DeviceTokenRepository.DeviceTokenSummary> owned =
                    tokens.stream().filter(t -> current.contains(t.getToken())).toList();
            if (owned.size() < tokens.size()) {
                log.debug("push skipped {} token(s) no longer owned/active", tokens.size() - owned.size());
            }
            return owned;
        } catch (RuntimeException e) {
            log.warn("push token ownership check failed, not sending: {}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    private void deliver(UUID userId, List<? extends DeviceTokenRepository.DeviceTokenSummary> tokens,
                         String title, String body, Map<String, String> data) {
        // Never log the title/body (they carry names) or a token value — id + count only.
        log.debug("push fan-out notificationId={} tokens={}",
                data != null ? data.get("notificationId") : null, tokens.size());
        if (tokens.isEmpty()) return;
        List<String> staleTokens = new ArrayList<>();
        ExternalCallFailure refusedMessage = null;
        AndroidConfig androidConfig = androidConfig(data);
        ApnsConfig apnsConfig = apnsConfig(data);
        for (DeviceTokenRepository.DeviceTokenSummary token : tokens) {
            try {
                Message message = Message.builder()
                        .setNotification(Notification.builder()
                                .setTitle(truncate(title, 100))
                                .setBody(truncate(body, 500))
                                .build())
                        .setAndroidConfig(androidConfig)
                        .setApnsConfig(apnsConfig)
                        .putAllData(data != null ? data : Map.of())
                        .setToken(token.getToken())
                        .build();
                firebaseSender.send(message);
            } catch (FirebaseMessagingException e) {
                MessagingErrorCode errorCode = e.getMessagingErrorCode();
                if (errorCode == MessagingErrorCode.UNREGISTERED) {
                    staleTokens.add(token.getToken());
                } else if (isInvalidArgument(e)) {
                    // Phase 791 D2: Google uses this code for a bad token and for a bad message.
                    Set<String> fields = namedFields(e);
                    if (fields.equals(Set.of(TOKEN_FIELD))) {
                        staleTokens.add(token.getToken());
                    } else if (refusedMessage == null) {
                        refusedMessage = invalidMessage(e, data, fields);
                    }
                } else {
                    // Phase 441: every other FCM failure is ONE ERROR (Sentry). UNREGISTERED and a bad token above
                    // stay silent: a stale device token is routine cleanup (deleted below), not a service failure.
                    fcmFailure(token, e.getHttpResponse() == null ? null : e.getHttpResponse().getStatusCode())
                            .reason(fcmReason(e))
                            .log(log, e);
                }
            } catch (Exception e) {
                // Phase 441: the FCM call (or the message build around it) failed without a provider answer.
                fcmFailure(token, null).reason(ExternalCallFailure.transportReason(e))
                        .detail(ExternalCallFailure.rootCauseName(e)).log(log, e);
            }
        }
        // One per send, not per device. No exception: Google's message repeats the refused value.
        if (refusedMessage != null) {
            refusedMessage.log(log);
        }
        if (!staleTokens.isEmpty()) {
            deviceTokenRepository.deleteByUserIdAndTokenIn(userId, staleTokens);
        }
    }

    /** The SDK reads the messaging code from Google's FCM detail only; a refused field answer has none. */
    private static boolean isInvalidArgument(FirebaseMessagingException e) {
        MessagingErrorCode code = e.getMessagingErrorCode();
        return code == MessagingErrorCode.INVALID_ARGUMENT
                || code == null && e.getErrorCode() == ErrorCode.INVALID_ARGUMENT;
    }

    /**
     * The fields Google's answer names, in its order; {@code message.token} alone for the documented bad-token answer;
     * empty when the answer cannot be read. Never throws: it runs in the send loop's {@code catch}.
     */
    private static Set<String> namedFields(FirebaseMessagingException e) {
        try {
            JsonNode error = JSON.readTree(e.getHttpResponse().getContent()).path("error");
            Set<String> fields = new LinkedHashSet<>();
            for (JsonNode detail : error.path("details")) {
                for (JsonNode violation : detail.path("fieldViolations")) {
                    String field = violation.path("field").asString("");
                    if (!field.isEmpty()) {
                        fields.add(field);
                    }
                }
            }
            boolean badToken = fields.isEmpty() && BAD_TOKEN_SENTENCE.equals(error.path("message").asString(""));
            return badToken ? Set.of(TOKEN_FIELD) : fields;
        } catch (RuntimeException unreadable) {
            return Set.of();
        }
    }

    /** Type and first named field only; never a value, a token or Google's text. */
    private static ExternalCallFailure invalidMessage(FirebaseMessagingException e, Map<String, String> data,
                                                      Set<String> fields) {
        String type = data == null ? null : data.get(TYPE_KEY);
        ExternalCallFailure failure = ExternalCallFailure.of("fcm", "send").reason("invalid_message")
                .detail("type=" + (type == null ? ExternalCallFailure.NONE : type)
                        + " field=" + fields.stream().findFirst().orElse(ExternalCallFailure.NONE));
        return e.getHttpResponse() == null ? failure : failure.http(e.getHttpResponse().getStatusCode());
    }

    /**
     * The messaging code, else the SDK code. The SDK's HttpClient 5 transport reports its own read timeout as
     * {@code UNKNOWN} without an HTTP answer; that stays {@code DEADLINE_EXCEEDED} (phase 706, D5).
     */
    private static String fcmReason(FirebaseMessagingException e) {
        if (e.getMessagingErrorCode() != null) {
            return e.getMessagingErrorCode().name();
        }
        boolean timedOut = e.getHttpResponse() == null
                && e.getErrorCode() == ErrorCode.UNKNOWN
                && ExternalCallFailure.TIMEOUT.equals(ExternalCallFailure.transportReason(e));
        return String.valueOf(timedOut ? ErrorCode.DEADLINE_EXCEEDED : e.getErrorCode());
    }

    /** The device row id, never the token value. */
    private static ExternalCallFailure fcmFailure(DeviceTokenRepository.DeviceTokenSummary token, Integer http) {
        ExternalCallFailure failure = ExternalCallFailure.of("fcm", "send").to("device:" + token.getId());
        return http == null ? failure : failure.http(http);
    }

    /**
     * D7 (phase 339): high priority so a killed/dozing device wakes for it, a 24h time-to-live so a
     * stale reminder is dropped rather than delivered days late, and the notification id as the
     * Android notification tag so a re-delivery replaces instead of stacking. No custom channel —
     * FCM's fallback channel is used; a named channel is deferred.
     */
    private static AndroidConfig androidConfig(Map<String, String> data) {
        AndroidConfig.Builder builder = AndroidConfig.builder()
                .setPriority(AndroidConfig.Priority.HIGH)
                .setTtl(PUSH_TTL.toMillis());
        String tag = tag(data);
        if (tag != null) {
            builder.setNotification(AndroidNotification.builder().setTag(tag).build());
        }
        return builder.build();
    }

    /**
     * Phase 637 (iOS parity): immediate alert push with the default sound and no badge; the same tag
     * Android uses becomes {@code apns-collapse-id} so a re-delivery replaces instead of stacking. No
     * tag (or one over 64 UTF-8 bytes, which APNs rejects), no collapse header. {@code apns-expiration} =
     * now + {@link #PUSH_TTL} (parity with the Android TTL). FCM ignores this for Android tokens (and AndroidConfig for iOS tokens).
     */
    private ApnsConfig apnsConfig(Map<String, String> data) {
        ApnsConfig.Builder builder = ApnsConfig.builder()
                .putHeader(APNS_PUSH_TYPE_HEADER, APNS_PUSH_TYPE_ALERT)
                .putHeader(APNS_PRIORITY_HEADER, APNS_PRIORITY_IMMEDIATE)
                .putHeader(APNS_EXPIRATION_HEADER, String.valueOf(clock.instant().plus(PUSH_TTL).getEpochSecond()))
                .setAps(Aps.builder().setSound(APNS_SOUND_DEFAULT).build());
        String tag = tag(data);
        if (tag != null && tag.getBytes(StandardCharsets.UTF_8).length <= APNS_COLLAPSE_ID_MAX_BYTES) {
            builder.putHeader(APNS_COLLAPSE_ID_HEADER, tag);
        }
        return builder.build();
    }

    private static String tag(Map<String, String> data) {
        return data != null ? data.get(TAG_KEY) : null;
    }

    /** Truncates by code point so a surrogate pair (emoji) is never split into a lone surrogate. */
    private static String truncate(String s, int max) {
        if (s == null) return null;
        if (s.codePointCount(0, s.length()) <= max) return s;
        return s.substring(0, s.offsetByCodePoints(0, max));
    }
}
