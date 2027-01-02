package com.beautica.notification.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.config.FirebaseConfig;
import com.beautica.notification.repository.DeviceTokenRepository;
import com.google.firebase.ErrorCode;
import com.google.firebase.IncomingHttpResponse;
import com.google.api.client.json.gson.GsonFactory;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PushNotificationServiceTest {

    @Mock
    private FirebaseConfig.FirebaseSender firebaseSender;

    @Mock
    private DeviceTokenRepository deviceTokenRepository;

    private static final Instant FIXED_NOW = Instant.parse("2026-12-12T10:00:00Z");

    private PushNotificationService pushNotificationService;

    private final Logger serviceLogger = (Logger) LoggerFactory.getLogger(PushNotificationService.class);
    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();

    @BeforeEach
    void captureLogs() {
        pushNotificationService = new PushNotificationService(
                firebaseSender, deviceTokenRepository, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
        logAppender.start();
        serviceLogger.addAppender(logAppender);
    }

    @AfterEach
    void detachLogs() {
        serviceLogger.detachAppender(logAppender);
        logAppender.stop();
    }

    private List<ILoggingEvent> errorEvents() {
        return logAppender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
    }

    @Test
    @DisplayName("phase 441: FCM INTERNAL — one ERROR external-call line, service=fcm reason=internal, device id only, exception attached")
    void should_logOneFcmError_when_firebaseThrowsInternal() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(deviceId, "fcm-secret-token-value");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        FirebaseMessagingException mockEx = mock(FirebaseMessagingException.class);
        when(mockEx.getMessagingErrorCode()).thenReturn(MessagingErrorCode.INTERNAL);
        doThrow(mockEx).when(firebaseSender).send(any(Message.class));

        pushNotificationService.sendToDevices(userId, List.of(token), "Title", "Body", Map.of());

        assertThat(errorEvents()).singleElement().satisfies(e -> {
            assertThat(e.getFormattedMessage()).isEqualTo("External call failed service=fcm op=send http=- "
                    + "reason=internal to=device:" + deviceId + " detail=-");
            assertThat(e.getThrowableProxy()).as("stack trace for Sentry").isNotNull();
        });
        assertThat(logAppender.list).noneMatch(e -> e.getFormattedMessage().contains("fcm-secret-token-value"));
    }

    @Test
    @DisplayName("phase 441: unexpected RuntimeException around the FCM call — one ERROR, reason=unexpected, root cause class as detail")
    void should_logOneFcmErrorWithUnexpectedReason_when_sendThrowsRuntimeException() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(deviceId, "fcm-runtime-token");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        doThrow(new IllegalStateException("boom")).when(firebaseSender).send(any(Message.class));

        pushNotificationService.sendToDevices(userId, List.of(token), "T", "B", Map.of());

        assertThat(errorEvents()).singleElement()
                .extracting(ILoggingEvent::getFormattedMessage)
                .isEqualTo("External call failed service=fcm op=send http=- reason=unexpected to=device:" + deviceId
                        + " detail=IllegalStateException");
    }

    @Test
    @DisplayName("phase 441: FCM UNREGISTERED — stale token cleanup, no ERROR (not a service failure)")
    void should_notLogError_when_firebaseReturnsUnregistered() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "fcm-stale-token");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        FirebaseMessagingException mockEx = mock(FirebaseMessagingException.class);
        when(mockEx.getMessagingErrorCode()).thenReturn(MessagingErrorCode.UNREGISTERED);
        doThrow(mockEx).when(firebaseSender).send(any(Message.class));

        pushNotificationService.sendToDevices(userId, List.of(token), "Title", "Body", Map.of());

        assertThat(errorEvents()).isEmpty();
    }

    @Test
    @DisplayName("should send to all devices when user has multiple tokens")
    void should_sendToAllDevices_when_userHasMultipleTokens() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary tokenA = buildSummary(UUID.randomUUID(), "fcm-token-a");
        DeviceTokenRepository.DeviceTokenSummary tokenB = buildSummary(UUID.randomUUID(), "fcm-token-b");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(tokenA, tokenB));

        pushNotificationService.sendToDevices(userId, List.of(tokenA, tokenB), "Title", "Body", Map.of());

        verify(firebaseSender, times(2)).send(any(Message.class));
    }

    @Test
    @DisplayName("should do nothing, and run no ownership query, when the plan carries no tokens")
    void should_doNothing_when_noTokens() throws Exception {
        UUID userId = UUID.randomUUID();

        pushNotificationService.sendToDevices(userId, List.of(), "Title", "Body", Map.of());

        verify(firebaseSender, never()).send(any(Message.class));
        verify(deviceTokenRepository, never()).findActiveTokenSummaryByUserId(any());
    }

    @Test
    @DisplayName("S4: a token re-registered to another user after prepare is NOT pushed to; one query per push")
    void should_skipToken_when_tokenNoLongerOwnedByRecipient() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary kept = buildSummary(UUID.randomUUID(), "still-mine");
        DeviceTokenRepository.DeviceTokenSummary moved = buildSummary(UUID.randomUUID(), "now-on-another-user");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(kept));
        ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);

        pushNotificationService.sendToDevices(userId, List.of(kept, moved), "Title", "Body", Map.of());

        verify(firebaseSender, times(1)).send(captor.capture());
        assertThat(getTokenFromMessage(captor.getValue())).isEqualTo("still-mine");
        verify(deviceTokenRepository, times(1)).findActiveTokenSummaryByUserId(userId);
    }

    @Test
    @DisplayName("S4: a deactivated token (no longer in the recipient's active set) is not pushed to")
    void should_sendNothing_when_allTokensDeactivated() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "was-active");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of());

        pushNotificationService.sendToDevices(userId, List.of(token), "Title", "Body", Map.of());

        verify(firebaseSender, never()).send(any(Message.class));
    }

    @Test
    @DisplayName("S4: fails closed — if the ownership query throws, nothing is sent and nothing escapes")
    void should_sendNothingAndNotThrow_when_ownershipQueryFails() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = mock(DeviceTokenRepository.DeviceTokenSummary.class);
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId))
                .thenThrow(new IllegalStateException("db down"));

        assertThatCode(() -> pushNotificationService.sendToDevices(userId, List.of(token), "T", "B", Map.of()))
                .doesNotThrowAnyException();

        verify(firebaseSender, never()).send(any(Message.class));
    }

    @Test
    @DisplayName("should delete token when Firebase returns UNREGISTERED")
    void should_deleteToken_when_firebaseReturnsUnregistered() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "the-stale-token");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));

        FirebaseMessagingException mockEx = mock(FirebaseMessagingException.class);
        when(mockEx.getMessagingErrorCode()).thenReturn(MessagingErrorCode.UNREGISTERED);
        doThrow(mockEx).when(firebaseSender).send(any(Message.class));

        pushNotificationService.sendToDevices(userId, List.of(token), "Title", "Body", null);

        verify(deviceTokenRepository).deleteByUserIdAndTokenIn(
                eq(userId),
                argThat(c -> c.contains("the-stale-token")));
    }

    // Phase 791 D2: the shapes below are NOT documented by Google; the two documented bodies run through the SDK in
    // FirebaseTransportTest.

    private static FirebaseMessagingException invalidArgument(MessagingErrorCode code) {
        FirebaseMessagingException mockEx = mock(FirebaseMessagingException.class);
        when(mockEx.getMessagingErrorCode()).thenReturn(code);
        lenient().when(mockEx.getErrorCode()).thenReturn(ErrorCode.INVALID_ARGUMENT);
        return mockEx;
    }

    private static FirebaseMessagingException answered(MessagingErrorCode code, String body) {
        FirebaseMessagingException mockEx = invalidArgument(code);
        IncomingHttpResponse response = mock(IncomingHttpResponse.class);
        when(response.getContent()).thenReturn(body);
        lenient().when(response.getStatusCode()).thenReturn(400);
        when(mockEx.getHttpResponse()).thenReturn(response);
        return mockEx;
    }

    private static String violations(String... fields) {
        String list = Stream.of(fields).map(f -> "{\"field\":\"" + f + "\"}").collect(Collectors.joining(","));
        return "{\"error\":{\"details\":[{\"fieldViolations\":[" + list + "]}]}}";
    }

    @ParameterizedTest
    @NullSource
    @EnumSource(value = MessagingErrorCode.class, names = "INVALID_ARGUMENT")
    @DisplayName("undocumented shape: only message.token named, with and without the messaging code — deleted")
    void should_deleteToken_when_onlyTheTokenFieldIsNamed(MessagingErrorCode code) throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "the-stale-token");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        FirebaseMessagingException named = answered(code, violations("message.token"));
        doThrow(named).when(firebaseSender).send(any(Message.class));

        pushNotificationService.sendToDevices(userId, List.of(token), "Title", "Body", null);

        verify(deviceTokenRepository).deleteByUserIdAndTokenIn(eq(userId), argThat(c -> c.contains("the-stale-token")));
        assertThat(errorEvents()).isEmpty();
    }

    @Test
    @DisplayName("undocumented shape: message.token and another field named — kept, ERROR")
    void should_keepToken_when_anotherFieldIsNamedBesideTheToken() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "kept-token");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        FirebaseMessagingException both = answered(null, violations("message.token", "message.data[0].value"));
        doThrow(both).when(firebaseSender).send(any(Message.class));

        pushNotificationService.sendToDevices(userId, List.of(token), "T", "B", Map.of("type", "BOOKING_CREATED"));

        verify(deviceTokenRepository, never()).deleteByUserIdAndTokenIn(any(), any());
        assertThat(errorEvents()).singleElement().extracting(ILoggingEvent::getFormattedMessage)
                .isEqualTo("External call failed service=fcm op=send http=400 reason=invalid_message to=- "
                        + "detail=type=BOOKING_CREATED field=message.token");
    }

    @Test
    @DisplayName("undocumented shape: the bad-token sentence beside another named field — kept, ERROR")
    void should_keepToken_when_sentenceComesWithAnotherField() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "kept-token");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        FirebaseMessagingException both = answered(null, "{\"error\":{\"message\":"
                + "\"The registration token is not a valid FCM registration token\","
                + "\"details\":[{\"fieldViolations\":[{\"field\":\"message.data[0].value\"}]}]}}");
        doThrow(both).when(firebaseSender).send(any(Message.class));

        pushNotificationService.sendToDevices(userId, List.of(token), "T", "B", null);

        verify(deviceTokenRepository, never()).deleteByUserIdAndTokenIn(any(), any());
        assertThat(errorEvents()).hasSize(1);
    }

    private static Stream<Arguments> unreadableAnswers() {
        FirebaseMessagingException throwing = answered(MessagingErrorCode.INVALID_ARGUMENT, "");
        when(throwing.getHttpResponse().getContent()).thenThrow(new IllegalStateException("unreadable"));
        return Stream.of(
                Arguments.of("no HTTP answer", invalidArgument(MessagingErrorCode.INVALID_ARGUMENT), "-"),
                Arguments.of("no body", answered(null, null), "400"),
                Arguments.of("not json", answered(null, "not json"), "400"),
                Arguments.of("empty object", answered(null, "{}"), "400"),
                Arguments.of("details not a list", answered(null, "{\"error\":{\"details\":\"x\"}}"), "400"),
                Arguments.of("getContent throws", throwing, "400"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadableAnswers")
    @DisplayName("undocumented shapes, unreadable: kept, ERROR with field=-, the next device still gets its push")
    void should_keepTokenAndGoOn_when_answerCannotBeRead(String shape, FirebaseMessagingException refusal, String http)
            throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary first = buildSummary(UUID.randomUUID(), "first-token");
        DeviceTokenRepository.DeviceTokenSummary second = buildSummary(UUID.randomUUID(), "second-token");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(first, second));
        when(firebaseSender.send(any(Message.class))).thenThrow(refusal).thenReturn("sent");

        pushNotificationService.sendToDevices(userId, List.of(first, second), "T", "B", Map.of("type", "X"));

        verify(firebaseSender, times(2)).send(any(Message.class));
        verify(deviceTokenRepository, never()).deleteByUserIdAndTokenIn(any(), any());
        assertThat(errorEvents()).singleElement().extracting(ILoggingEvent::getFormattedMessage)
                .isEqualTo("External call failed service=fcm op=send http=" + http
                        + " reason=invalid_message to=- detail=type=X field=-");
    }

    @Test
    @DisplayName("refused message and no data: one ERROR with type=-, no exception attached")
    void should_logErrorWithoutException_when_dataIsNull() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "t");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        FirebaseMessagingException refusal = invalidArgument(MessagingErrorCode.INVALID_ARGUMENT);
        doThrow(refusal).when(firebaseSender).send(any(Message.class));

        pushNotificationService.sendToDevices(userId, List.of(token), "T", "B", null);

        assertThat(errorEvents()).singleElement().satisfies(e -> {
            assertThat(e.getFormattedMessage()).endsWith("detail=type=- field=-");
            assertThat(e.getThrowableProxy()).isNull();
        });
    }

    @Test
    @DisplayName("should not throw and keep the token when Firebase throws another error")
    void should_notThrowAndKeepToken_when_firebaseThrowsOtherError() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "fcm-error-token");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));

        FirebaseMessagingException mockEx = mock(FirebaseMessagingException.class);
        when(mockEx.getMessagingErrorCode()).thenReturn(MessagingErrorCode.INTERNAL);
        doThrow(mockEx).when(firebaseSender).send(any(Message.class));

        assertThatCode(() -> pushNotificationService.sendToDevices(userId, List.of(token), "Title", "Body", null))
                .doesNotThrowAnyException();
        verify(deviceTokenRepository, never()).deleteByUserIdAndTokenIn(any(), any());
    }

    @Test
    @DisplayName("should truncate title when title exceeds limit")
    void should_truncateTitle_when_titleExceedsLimit() throws Exception {
        // Arrange
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "fcm-token-a");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        String longTitle = "A".repeat(200);
        ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);

        // Act
        pushNotificationService.sendToDevices(userId, List.of(token), longTitle, "Body", Map.of());

        // Assert
        verify(firebaseSender).send(captor.capture());
        String capturedTitle = getTitleFromMessage(captor.getValue());
        assertThat(capturedTitle).isNotNull();
        assertThat(capturedTitle.length()).isLessThanOrEqualTo(100);
        verify(deviceTokenRepository, never()).deleteByUserIdAndTokenIn(any(), any());
    }

    @Test
    @DisplayName("NullPointerException thrown when userId is null")
    void should_throwNullPointerException_when_userIdIsNull() {
        // Act + Assert
        assertThatThrownBy(() -> pushNotificationService.sendToDevices(null, List.of(), "title", "body", Map.of()))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("userId must not be null");
    }

    private static String getTitleFromMessage(Message message) throws Exception {
        Field notifField = Message.class.getDeclaredField("notification");
        notifField.setAccessible(true);
        Object notification = notifField.get(message);

        Field titleField = notification.getClass().getDeclaredField("title");
        titleField.setAccessible(true);
        return (String) titleField.get(notification);
    }

    private static String getTokenFromMessage(Message message) throws Exception {
        Field tokenField = Message.class.getDeclaredField("token");
        tokenField.setAccessible(true);
        return (String) tokenField.get(message);
    }

    private static String getBodyFromMessage(Message message) throws Exception {
        Field notifField = Message.class.getDeclaredField("notification");
        notifField.setAccessible(true);
        Object notification = notifField.get(message);

        Field bodyField = notification.getClass().getDeclaredField("body");
        bodyField.setAccessible(true);
        return (String) bodyField.get(notification);
    }

    private static String fieldJson(Message message, String fieldName) throws Exception {
        Field field = Message.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return GsonFactory.getDefaultInstance().toString(field.get(message));
    }

    // Fixtures captured from the pre-phase-637 code (AndroidConfig serialised via GsonFactory).
    private static final String ANDROID_WITH_TAG_FIXTURE =
            "{\"notification\":{\"tag\":\"n-1\"},\"priority\":\"high\",\"ttl\":\"86400s\"}";
    private static final String ANDROID_NO_TAG_FIXTURE = "{\"priority\":\"high\",\"ttl\":\"86400s\"}";

    private Message sendAndCapture(Map<String, String> data) throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "fcm-token-apns");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);

        pushNotificationService.sendToDevices(userId, List.of(token), "Title", "Body", data);

        verify(firebaseSender).send(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("should add ApnsConfig with collapse id = tag, default sound, alert type and priority 10 when a tag exists")
    void should_addApnsConfigWithCollapseId_when_tagPresent() throws Exception {
        Message message = sendAndCapture(Map.of("notificationId", "n-1"));

        String apns = fieldJson(message, "apnsConfig");

        assertThat(apns).contains("\"apns-collapse-id\":\"n-1\"")
                .contains("\"apns-push-type\":\"alert\"")
                .contains("\"apns-priority\":\"10\"")
                .contains("\"sound\":\"default\"")
                .doesNotContain("badge");
    }

    @Test
    @DisplayName("should omit the apns-collapse-id header when there is no tag")
    void should_omitCollapseId_when_noTag() throws Exception {
        Message message = sendAndCapture(Map.of());

        String apns = fieldJson(message, "apnsConfig");

        assertThat(apns).doesNotContain("apns-collapse-id")
                .contains("\"apns-push-type\":\"alert\"")
                .contains("\"apns-priority\":\"10\"")
                .contains("\"sound\":\"default\"");
    }

    @Test
    @DisplayName("should set apns-expiration to now + 24h epoch seconds")
    void should_setApnsExpiration_when_sent() throws Exception {
        Message message = sendAndCapture(Map.of());

        assertThat(fieldJson(message, "apnsConfig"))
                .contains("\"apns-expiration\":\"" + (FIXED_NOW.getEpochSecond() + 86400) + "\"");
    }

    @Test
    @DisplayName("should omit apns-collapse-id when the tag is 65 bytes")
    void should_omitCollapseId_when_tagOver64Bytes() throws Exception {
        Message message = sendAndCapture(Map.of("notificationId", "a".repeat(65)));

        assertThat(fieldJson(message, "apnsConfig")).doesNotContain("apns-collapse-id");
    }

    @Test
    @DisplayName("should set apns-collapse-id when the tag is exactly 64 bytes")
    void should_setCollapseId_when_tagIs64Bytes() throws Exception {
        String tag = "a".repeat(64);

        Message message = sendAndCapture(Map.of("notificationId", tag));

        assertThat(fieldJson(message, "apnsConfig")).contains("\"apns-collapse-id\":\"" + tag + "\"");
    }

    @Test
    @DisplayName("should omit apns-collapse-id when the tag is 33 two-byte chars (66 UTF-8 bytes, under 64 chars)")
    void should_omitCollapseId_when_tagOver64BytesButUnder64Chars() throws Exception {
        Message message = sendAndCapture(Map.of("notificationId", "\u00e9".repeat(33)));

        assertThat(fieldJson(message, "apnsConfig")).doesNotContain("apns-collapse-id");
    }

    @Test
    @DisplayName("should set apns-collapse-id when the tag is 32 two-byte chars (exactly 64 UTF-8 bytes)")
    void should_setCollapseId_when_multibyteTagIsExactly64Bytes() throws Exception {
        String tag = "\u00e9".repeat(32);

        Message message = sendAndCapture(Map.of("notificationId", tag));

        assertThat(fieldJson(message, "apnsConfig")).contains("apns-collapse-id");
    }

    @Test
    @DisplayName("should keep the Android config identical to the pre-change fixture when a tag exists")
    void should_keepAndroidConfigUnchanged_when_tagPresent() throws Exception {
        Message message = sendAndCapture(Map.of("notificationId", "n-1"));

        assertThat(fieldJson(message, "androidConfig")).isEqualTo(ANDROID_WITH_TAG_FIXTURE);
    }

    @Test
    @DisplayName("should keep the Android config identical to the pre-change fixture when there is no tag")
    void should_keepAndroidConfigUnchanged_when_noTag() throws Exception {
        Message message = sendAndCapture(Map.of());

        assertThat(fieldJson(message, "androidConfig")).isEqualTo(ANDROID_NO_TAG_FIXTURE);
    }

    @Test
    @DisplayName("should truncate body when body exceeds limit")
    void should_truncateBody_when_bodyExceedsLimit() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "fcm-token-body");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        String longBody = "B".repeat(600);
        ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);

        pushNotificationService.sendToDevices(userId, List.of(token), "Title", longBody, Map.of());

        verify(firebaseSender).send(captor.capture());
        String capturedBody = getBodyFromMessage(captor.getValue());
        assertThat(capturedBody).isNotNull();
        assertThat(capturedBody.length()).isLessThanOrEqualTo(500);
    }

    @Test
    @DisplayName("should truncate by code point, never leaving a lone surrogate, when emoji straddle the limit")
    void should_notSplitSurrogatePair_when_truncatingEmojiText() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "fcm-token-emoji");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        // 99 BMP chars + 5 astral emoji: a UTF-16 cut at 100 would land BETWEEN a surrogate pair.
        String title = "A".repeat(99) + "💅".repeat(5);
        String body = "B".repeat(499) + "💅".repeat(5);
        ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);

        pushNotificationService.sendToDevices(userId, List.of(token), title, body, Map.of());

        verify(firebaseSender).send(captor.capture());
        String sentTitle = getTitleFromMessage(captor.getValue());
        String sentBody = getBodyFromMessage(captor.getValue());
        assertThat(sentTitle.codePointCount(0, sentTitle.length())).isEqualTo(100);
        assertThat(sentBody.codePointCount(0, sentBody.length())).isEqualTo(500);
        assertThat(Character.isHighSurrogate(sentTitle.charAt(sentTitle.length() - 1))).isFalse();
        assertThat(Character.isHighSurrogate(sentBody.charAt(sentBody.length() - 1))).isFalse();
    }

    @Test
    @DisplayName("sendToDevices fans out to the PRE-LOADED tokens that are still owned (one ownership query)")
    void should_sendToPreloadedTokens_when_sendToDevices() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary tokenA = buildSummary(UUID.randomUUID(), "pre-a");
        DeviceTokenRepository.DeviceTokenSummary tokenB = buildSummary(UUID.randomUUID(), "pre-b");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(tokenA, tokenB));

        pushNotificationService.sendToDevices(userId, List.of(tokenA, tokenB), "Title", "Body", Map.of());

        verify(firebaseSender, times(2)).send(any(Message.class));
        verify(deviceTokenRepository, times(1)).findActiveTokenSummaryByUserId(userId);
    }

    @Test
    @DisplayName("sendToDevices purges a stale pre-loaded token on UNREGISTERED")
    void should_deleteStaleToken_when_sendToDevicesGetsUnregistered() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "pre-stale");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        FirebaseMessagingException mockEx = mock(FirebaseMessagingException.class);
        when(mockEx.getMessagingErrorCode()).thenReturn(MessagingErrorCode.UNREGISTERED);
        doThrow(mockEx).when(firebaseSender).send(any(Message.class));

        pushNotificationService.sendToDevices(userId, List.of(token), "Title", "Body", null);

        verify(deviceTokenRepository).deleteByUserIdAndTokenIn(eq(userId), argThat(c -> c.contains("pre-stale")));
    }

    @Test
    @DisplayName("should not throw and should not delete token when unexpected RuntimeException occurs")
    void should_notThrowAndNotDeleteToken_when_unexpectedRuntimeException() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token = buildSummary(UUID.randomUUID(), "fcm-runtime-err-token");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token));
        doThrow(new RuntimeException("unexpected")).when(firebaseSender).send(any(Message.class));

        assertThatCode(() -> pushNotificationService.sendToDevices(userId, List.of(token), "T", "B", Map.of()))
                .doesNotThrowAnyException();
        verify(deviceTokenRepository, never()).deleteByUserIdAndTokenIn(any(), any());
    }

    @Test
    @DisplayName("should batch-delete both stale tokens when two tokens return UNREGISTERED")
    void should_batchDeleteBothStaleTokens_when_twoTokensReturnUnregistered() throws Exception {
        UUID userId = UUID.randomUUID();
        DeviceTokenRepository.DeviceTokenSummary token1 = buildSummary(UUID.randomUUID(), "stale-token-1");
        DeviceTokenRepository.DeviceTokenSummary token2 = buildSummary(UUID.randomUUID(), "stale-token-2");
        when(deviceTokenRepository.findActiveTokenSummaryByUserId(userId)).thenReturn(List.of(token1, token2));

        FirebaseMessagingException mockEx = mock(FirebaseMessagingException.class);
        when(mockEx.getMessagingErrorCode()).thenReturn(MessagingErrorCode.UNREGISTERED);
        doThrow(mockEx).when(firebaseSender).send(any(Message.class));

        pushNotificationService.sendToDevices(userId, List.of(token1, token2), "Title", "Body", Map.of());

        ArgumentCaptor<Collection<String>> tokensCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(deviceTokenRepository, times(1)).deleteByUserIdAndTokenIn(eq(userId), tokensCaptor.capture());
        assertThat(tokensCaptor.getValue()).containsExactlyInAnyOrder("stale-token-1", "stale-token-2");
    }

    private DeviceTokenRepository.DeviceTokenSummary buildSummary(UUID id, String rawToken) {
        DeviceTokenRepository.DeviceTokenSummary summary = mock(DeviceTokenRepository.DeviceTokenSummary.class);
        // getId() is only accessed in the ERROR line on the exception path — lenient avoids UnnecessaryStubbingException
        // in happy-path tests where no exception is thrown
        lenient().when(summary.getId()).thenReturn(id);
        when(summary.getToken()).thenReturn(rawToken);
        return summary;
    }
}
