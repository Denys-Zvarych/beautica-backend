package com.beautica.media.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.common.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Error;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link R2StorageService}. Pure JUnit 5 + Mockito — no Spring context.
 *
 * <p>Construction strategy mirrors {@code EmailServiceTest}: instantiate the service
 * directly with explicit constructor arguments so we can exercise both enabled
 * ({@code Optional.of(s3Client)}) and disabled ({@code Optional.empty()}) modes
 * from the same test class.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("R2StorageService — unit")
class R2StorageServiceTest {

    private static final String BUCKET = "beautica-media";
    private static final String PUBLIC_URL = "https://pub.example.r2.dev";
    private static final String PUBLIC_URL_TRAILING = "https://pub.example.r2.dev/";
    private static final String KEY = "uuid-key";
    private static final String CONTENT_TYPE = "image/jpeg";
    private static final byte[] PAYLOAD = "hello".getBytes();

    @Mock
    private S3Client s3Client;

    @Mock
    private CloudflareCachePurger purger;

    // ── Logback ListAppender wiring ───────────────────────────────────────────

    private ListAppender<ILoggingEvent> listAppender;

    @BeforeEach
    void attachListAppender() {
        Logger r2Logger = (Logger) LoggerFactory.getLogger(R2StorageService.class);
        listAppender = new ListAppender<>();
        listAppender.start();
        r2Logger.addAppender(listAppender);
    }

    @AfterEach
    void detachListAppender() {
        Logger r2Logger = (Logger) LoggerFactory.getLogger(R2StorageService.class);
        r2Logger.detachAppender(listAppender);
        listAppender.stop();
    }

    // ── A8: disabled-mode log-key-redaction tests ─────────────────────────────

    private static final Pattern UUID_PATTERN =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    @Test
    @DisplayName("disabled-mode uploadFile WARN log contains '[key omitted]' and no UUID-shaped string")
    void should_redactKeyInLog_when_uploadFileCalledWithR2DisabledAndUuidKey() {
        // Arrange — key that is UUID-shaped; must not appear in the WARN log
        String uuidKey = UUID.randomUUID().toString();
        R2StorageService service = new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger);
        listAppender.list.clear(); // discard boot-time WARN from constructor

        // Act
        service.uploadFile(uuidKey, new ByteArrayInputStream(PAYLOAD), PAYLOAD.length, CONTENT_TYPE);

        // Assert
        List<ILoggingEvent> warns = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN)
                .toList();
        assertThat(warns).as("exactly one WARN emitted during disabled-mode uploadFile").hasSize(1);

        String formattedMessage = warns.get(0).getFormattedMessage();
        assertThat(formattedMessage)
                .as("log must contain the sentinel '[key omitted]'")
                .contains("[key omitted]");
        assertThat(UUID_PATTERN.matcher(formattedMessage).find())
                .as("log must not contain a UUID-shaped string (key redacted)")
                .isFalse();
        assertThat(formattedMessage)
                .as("log must not contain the raw key value")
                .doesNotContain(uuidKey);
    }

    @Test
    @DisplayName("disabled-mode deleteFile WARN log contains '[key omitted]' and no UUID-shaped string")
    void should_redactKeyInLog_when_deleteFileCalledWithR2DisabledAndUuidKey() {
        // Arrange
        String uuidKey = UUID.randomUUID().toString();
        R2StorageService service = new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger);
        listAppender.list.clear();

        // Act
        service.deleteFile(uuidKey);

        // Assert
        List<ILoggingEvent> warns = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN)
                .toList();
        assertThat(warns).as("exactly one WARN emitted during disabled-mode deleteFile").hasSize(1);

        String formattedMessage = warns.get(0).getFormattedMessage();
        assertThat(formattedMessage)
                .as("log must contain the sentinel '[key omitted]'")
                .contains("[key omitted]");
        assertThat(UUID_PATTERN.matcher(formattedMessage).find())
                .as("log must not contain a UUID-shaped string (key redacted)")
                .isFalse();
        assertThat(formattedMessage)
                .as("log must not contain the raw key value")
                .doesNotContain(uuidKey);
    }

    @Test
    @DisplayName("disabled-mode buildPublicUrl WARN log contains '[key omitted]' and no UUID-shaped string")
    void should_redactKeyInLog_when_buildPublicUrlCalledWithR2DisabledAndUuidKey() {
        // Arrange
        String uuidKey = UUID.randomUUID().toString();
        R2StorageService service = new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger);
        listAppender.list.clear();

        // Act
        service.buildPublicUrl(uuidKey);

        // Assert
        List<ILoggingEvent> warns = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN)
                .toList();
        assertThat(warns).as("exactly one WARN emitted during disabled-mode buildPublicUrl").hasSize(1);

        String formattedMessage = warns.get(0).getFormattedMessage();
        assertThat(formattedMessage)
                .as("log must contain the sentinel '[key omitted]'")
                .contains("[key omitted]");
        assertThat(UUID_PATTERN.matcher(formattedMessage).find())
                .as("log must not contain a UUID-shaped string (key redacted)")
                .isFalse();
        assertThat(formattedMessage)
                .as("log must not contain the raw key value")
                .doesNotContain(uuidKey);
    }

    @Test
    @DisplayName("isEnabled reflects whether an S3Client is wired")
    void should_reflectFlag_when_isEnabledCalled() {
        assertThat(new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger).isEnabled()).isFalse();
        assertThat(new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger).isEnabled()).isTrue();
    }

    @Test
    @DisplayName("throws IllegalStateException when R2 is enabled and bucket name is blank")
    void should_throwIllegalState_when_r2EnabledAndBucketNameIsBlank() {
        assertThatThrownBy(() ->
                new R2StorageService(Optional.of(s3Client), "", PUBLIC_URL, purger))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("app.cloudflare-r2.bucket is blank")
            .hasMessageNotContaining("bucket-name");
    }

    @Test
    @DisplayName("throws IllegalStateException when R2 is enabled and public URL is blank")
    void should_throwIllegalState_when_r2EnabledAndPublicUrlIsBlank() {
        assertThatThrownBy(() ->
                new R2StorageService(Optional.of(s3Client), BUCKET, "", purger))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("public-url");
    }

    @Test
    @DisplayName("uploadFile returns early without S3 interaction and never reads the stream when R2 is disabled")
    void should_returnEarly_when_uploadFileCalledWithR2Disabled() {
        R2StorageService service = new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger);
        ByteArrayInputStream content = new ByteArrayInputStream(PAYLOAD);

        service.uploadFile(KEY, content, PAYLOAD.length, CONTENT_TYPE);

        // No S3 interaction — disabled mode is a pure no-op.
        verifyNoInteractions(s3Client);
        // Stream must be untouched — available() on ByteArrayInputStream reflects remaining bytes.
        // If the service had read any bytes, available() would be less than PAYLOAD.length.
        assertThat(content.available())
                .as("disabled-mode uploadFile must not consume any bytes from the input stream")
                .isEqualTo(PAYLOAD.length);
    }

    @Test
    @DisplayName("uploadFile sends the phase-417 Cache-Control (1 d browser, 7 d edge, immutable) on every PutObjectRequest")
    void should_setImmutableCacheControl_when_uploadFileCalledWithR2Enabled() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        InputStream content = new ByteArrayInputStream(PAYLOAD);
        ArgumentCaptor<PutObjectRequest> requestCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);

        service.uploadFile(KEY, content, PAYLOAD.length, CONTENT_TYPE);

        verify(s3Client).putObject(requestCaptor.capture(), any(RequestBody.class));
        assertThat(requestCaptor.getValue().cacheControl())
                .isEqualTo("public, max-age=86400, s-maxage=604800, immutable");
    }

    @Test
    @DisplayName("phase 615: the bytes overload sends bucket/key/contentType/length and the immutable Cache-Control")
    void should_putBytesWithImmutableCacheControl_when_bytesOverloadCalledWithR2Enabled() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        ArgumentCaptor<PutObjectRequest> requestCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);

        service.uploadFile(KEY, PAYLOAD, CONTENT_TYPE);

        verify(s3Client).putObject(requestCaptor.capture(), any(RequestBody.class));
        PutObjectRequest request = requestCaptor.getValue();
        assertThat(request.bucket()).isEqualTo(BUCKET);
        assertThat(request.key()).isEqualTo(KEY);
        assertThat(request.contentType()).isEqualTo(CONTENT_TYPE);
        assertThat(request.contentLength()).isEqualTo(PAYLOAD.length);
        assertThat(request.cacheControl()).isEqualTo("public, max-age=86400, s-maxage=604800, immutable");
    }

    @Test
    @DisplayName("in-place stripped WebP: contentLength and the streamed bytes are the stripped prefix, never the Exif tail")
    void should_streamOnlyStrippedPrefix_when_arrayCarriesStrippedExifTail() throws Exception {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        byte[] dirty = com.beautica.media.ImageFixtures.webpVp8x(0x20 | 0x08, 64, 64,
                com.beautica.media.ImageFixtures.losslessChunk(64, 64),
                com.beautica.media.ImageFixtures.webpChunk("EXIF",
                        "Exif\0\0GPSLatitude".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)));
        com.beautica.media.validation.ValidatedImage image =
                com.beautica.media.validation.ImageStructureValidator.validate(dirty, "image/webp");
        assertThat(new String(image.array(), java.nio.charset.StandardCharsets.ISO_8859_1))
                .as("precondition: the leftover EXIF tail is still in the backing array").contains("Exif\0\0");
        ArgumentCaptor<PutObjectRequest> requestCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);
        ArgumentCaptor<RequestBody> bodyCaptor = ArgumentCaptor.forClass(RequestBody.class);

        service.uploadFile(KEY, image.array(), image.length(), "image/webp");

        verify(s3Client).putObject(requestCaptor.capture(), bodyCaptor.capture());
        byte[] streamed = bodyCaptor.getValue().contentStreamProvider().newStream().readAllBytes();
        assertThat(requestCaptor.getValue().contentLength()).isEqualTo(image.length());
        assertThat(streamed).isEqualTo(image.bytes());
        assertThat(new String(streamed, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("Exif\0\0");
    }

    @Test
    @DisplayName("the 4-arg byte upload rejects a length outside the array without touching S3")
    void should_rejectLength_when_outsideTheArray() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        assertThatThrownBy(() -> service.uploadFile(KEY, PAYLOAD, PAYLOAD.length + 1, CONTENT_TYPE))
                .isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> service.uploadFile(KEY, PAYLOAD, -1, CONTENT_TYPE))
                .isInstanceOf(IndexOutOfBoundsException.class);
        verifyNoInteractions(s3Client);
    }

    @Test
    @DisplayName("phase 615: the bytes overload is a no-op without S3 interaction when R2 is disabled")
    void should_returnEarly_when_bytesOverloadCalledWithR2Disabled() {
        R2StorageService service = new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger);

        service.uploadFile(KEY, PAYLOAD, CONTENT_TYPE);

        verifyNoInteractions(s3Client);
    }

    @Test
    @DisplayName("B539: uploadFile with an explicit Cache-Control (category icons: 1 year, immutable) sends exactly it")
    void should_sendExplicitCacheControl_when_uploadFileCalledWithCacheControl() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        InputStream content = new ByteArrayInputStream(PAYLOAD);
        ArgumentCaptor<PutObjectRequest> requestCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);

        service.uploadFile(KEY, content, PAYLOAD.length, "image/svg+xml", "public, max-age=31536000, immutable");

        verify(s3Client).putObject(requestCaptor.capture(), any(RequestBody.class));
        assertThat(requestCaptor.getValue().cacheControl()).isEqualTo("public, max-age=31536000, immutable");
        assertThat(requestCaptor.getValue().contentType()).isEqualTo("image/svg+xml");
    }

    @Test
    @DisplayName("uploadFile calls putObject with correct bucket/key/contentType/contentLength when enabled")
    void should_callPutObject_when_uploadFileCalledWithR2Enabled() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        InputStream content = new ByteArrayInputStream(PAYLOAD);
        ArgumentCaptor<PutObjectRequest> requestCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);

        service.uploadFile(KEY, content, PAYLOAD.length, CONTENT_TYPE);

        verify(s3Client).putObject(requestCaptor.capture(), any(RequestBody.class));
        PutObjectRequest captured = requestCaptor.getValue();
        assertThat(captured.bucket()).isEqualTo(BUCKET);
        assertThat(captured.key()).isEqualTo(KEY);
        assertThat(captured.contentType()).isEqualTo(CONTENT_TYPE);
        assertThat(captured.contentLength()).isEqualTo((long) PAYLOAD.length);
    }

    @Test
    @DisplayName("deleteFile returns early without S3 interaction when R2 is disabled")
    void should_returnEarly_when_deleteFileCalledWithR2Disabled() {
        R2StorageService service = new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger);

        service.deleteFile(KEY);

        verifyNoInteractions(s3Client);
    }

    @Test
    @DisplayName("deleteFile calls deleteObject with correct bucket/key when enabled")
    void should_callDeleteObject_when_deleteFileCalledWithR2Enabled() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        ArgumentCaptor<DeleteObjectRequest> requestCaptor = ArgumentCaptor.forClass(DeleteObjectRequest.class);

        service.deleteFile(KEY);

        verify(s3Client).deleteObject(requestCaptor.capture());
        DeleteObjectRequest captured = requestCaptor.getValue();
        assertThat(captured.bucket()).isEqualTo(BUCKET);
        assertThat(captured.key()).isEqualTo(KEY);
    }

    @Test
    @DisplayName("buildPublicUrl returns empty string when R2 is disabled")
    void should_returnEmptyString_when_buildPublicUrlCalledWithR2Disabled() {
        R2StorageService service = new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger);

        String url = service.buildPublicUrl(KEY);

        assertThat(url).isEmpty();
    }

    @Test
    @DisplayName("buildPublicUrl concatenates configured public URL prefix and key when enabled")
    void should_concatenatePublicUrlAndKey_when_buildPublicUrlCalledWithR2Enabled() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        String url = service.buildPublicUrl(KEY);

        assertThat(url).isEqualTo("https://pub.example.r2.dev/uuid-key");
    }

    @Test
    @DisplayName("buildPublicUrl strips trailing slash so concatenation never produces double slash")
    void should_stripTrailingSlash_when_publicUrlHasTrailingSlash() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL_TRAILING, purger);

        String url = service.buildPublicUrl(KEY);

        assertThat(url)
                .as("trailing slash on public-url must not cascade into the final URL")
                .isEqualTo("https://pub.example.r2.dev/uuid-key")
                .doesNotContain("//uuid-key");
    }

    @Test
    @DisplayName("uploadFile translates S3Exception to BusinessException (502) without leaking SDK details")
    void should_translateS3Exception_when_uploadFileFails() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        InputStream content = new ByteArrayInputStream(PAYLOAD);
        S3Exception sdkException = (S3Exception) S3Exception.builder().message("fail").build();
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(sdkException);

        assertThatThrownBy(() -> service.uploadFile(KEY, content, PAYLOAD.length, CONTENT_TYPE))
                .isInstanceOf(BusinessException.class)
                .hasMessageNotContainingAny("fail", "S3Exception")
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(HttpStatus.BAD_GATEWAY);

        // Sanity: the failing call was attempted exactly once, never silently swallowed.
        verify(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
        verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    @DisplayName("uploadFile translates SdkClientException to BusinessException (502) without leaking SDK details")
    void should_translateSdkClientException_when_uploadFileFails() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        InputStream content = new ByteArrayInputStream(PAYLOAD);
        SdkClientException sdkException = SdkClientException.builder().message("network down").build();
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(sdkException);

        assertThatThrownBy(() -> service.uploadFile(KEY, content, PAYLOAD.length, CONTENT_TYPE))
                .isInstanceOf(BusinessException.class)
                .hasMessageNotContainingAny("network down", "SdkClientException")
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(HttpStatus.BAD_GATEWAY);

        // Sanity: the failing call was attempted exactly once, never silently swallowed.
        verify(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
        verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    @DisplayName("deleteFile translates S3Exception to BusinessException (502) without leaking SDK details")
    void should_translateS3Exception_when_deleteFileFails() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        S3Exception sdkException = (S3Exception) S3Exception.builder().message("fail").build();
        when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenThrow(sdkException);

        assertThatThrownBy(() -> service.deleteFile(KEY))
                .isInstanceOf(BusinessException.class)
                .hasMessageNotContainingAny("fail", "S3Exception")
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(HttpStatus.BAD_GATEWAY);

        // Sanity: the failing call was attempted exactly once, never silently swallowed.
        verify(s3Client).deleteObject(any(DeleteObjectRequest.class));
        verify(s3Client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    @DisplayName("deleteFile translates SdkClientException to BusinessException (502) without leaking SDK details")
    void should_translateSdkClientException_when_deleteFileFails() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        SdkClientException sdkException = SdkClientException.builder().message("network down").build();
        when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenThrow(sdkException);

        assertThatThrownBy(() -> service.deleteFile(KEY))
                .isInstanceOf(BusinessException.class)
                .hasMessageNotContainingAny("network down", "SdkClientException")
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(HttpStatus.BAD_GATEWAY);

        // Sanity: the failing call was attempted exactly once, never silently swallowed.
        verify(s3Client).deleteObject(any(DeleteObjectRequest.class));
        verify(s3Client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    // ── MEDIUM-1: enabled-mode error log key redaction ────────────────────────

    @Test
    @DisplayName("ERROR log (phase 441 template) omits the R2 key when uploadFile fails in enabled mode")
    void should_omitKeyInErrorLog_when_uploadFailsInEnabledMode() {
        // Arrange
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        listAppender.list.clear();
        S3Exception sdkException = (S3Exception) S3Exception.builder().message("fail").build();
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(sdkException);
        InputStream content = new ByteArrayInputStream(PAYLOAD);

        // Act — expect the BusinessException to be thrown; we are testing the log side-effect
        try {
            service.uploadFile("test-key", content, PAYLOAD.length, CONTENT_TYPE);
        } catch (Exception ignored) {
            // BusinessException is expected — we care only about the ERROR log entry
        }

        // Assert
        List<ILoggingEvent> errors = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.ERROR)
                .toList();
        assertThat(errors).as("exactly one ERROR log emitted on upload failure").hasSize(1);
        String formattedMessage = errors.get(0).getFormattedMessage();
        assertThat(formattedMessage)
                .as("phase 441: the stable external-call template, with no key field")
                .startsWith("External call failed service=r2 op=upload ");
        assertThat(errors.get(0).getThrowableProxy()).as("SDK exception attached for Sentry").isNotNull();
        assertThat(formattedMessage)
                .as("ERROR log must not contain the raw R2 key")
                .doesNotContain("test-key");
    }

    @Test
    @DisplayName("ERROR log (phase 441 template) omits the R2 key when deleteFile fails in enabled mode")
    void should_omitKeyInErrorLog_when_deleteFailsInEnabledMode() {
        // Arrange
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        listAppender.list.clear();
        S3Exception sdkException = (S3Exception) S3Exception.builder().message("fail").build();
        when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenThrow(sdkException);

        // Act — expect the BusinessException to be thrown; we are testing the log side-effect
        try {
            service.deleteFile("test-key");
        } catch (Exception ignored) {
            // BusinessException is expected — we care only about the ERROR log entry
        }

        // Assert
        List<ILoggingEvent> errors = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.ERROR)
                .toList();
        assertThat(errors).as("exactly one ERROR log emitted on delete failure").hasSize(1);
        String formattedMessage = errors.get(0).getFormattedMessage();
        assertThat(formattedMessage)
                .as("phase 441: the stable external-call template, with no key field")
                .startsWith("External call failed service=r2 op=delete ");
        assertThat(errors.get(0).getThrowableProxy()).as("SDK exception attached for Sentry").isNotNull();
        assertThat(formattedMessage)
                .as("ERROR log must not contain the raw R2 key")
                .doesNotContain("test-key");
    }

    // ── Fix 9 — null/empty key boundary: pin current behaviour ───────────────

    @Test
    @DisplayName("forwards null key to SDK without service-level guard on uploadFile (enabled mode) — behaviour pinned")
    void should_forwardNullKey_when_keyIsNullOnUpload() {
        // The service has no null-key guard: a null key is forwarded straight to the AWS SDK
        // builder. In the Mockito-mock context the builder accepts null and the mock's putObject
        // returns null (no exception). Pin this observable behaviour so a future null-guard
        // addition is a visible, deliberate change tracked by a green→red flip here.
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        ByteArrayInputStream content = new ByteArrayInputStream("data".getBytes());
        ArgumentCaptor<PutObjectRequest> captor = ArgumentCaptor.forClass(PutObjectRequest.class);

        service.uploadFile(null, content, 4L, CONTENT_TYPE);

        verify(s3Client).putObject(captor.capture(), any(RequestBody.class));
        assertThat(captor.getValue().key())
                .as("null key must be forwarded to the SDK unchanged — no service-level guard exists")
                .isNull();
    }

    @Test
    @DisplayName("calls deleteObject with an empty key when deleteFile receives empty string (enabled mode — no service-level guard)")
    void should_callDeleteObjectWithEmptyKey_when_keyIsEmptyOnDelete() {
        // The service has no empty-key guard; an empty key is passed straight to the SDK.
        // With a Mockito mock the call completes without exception — pin this behaviour so
        // a future null/empty guard is a visible, deliberate change.
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        ArgumentCaptor<DeleteObjectRequest> captor = ArgumentCaptor.forClass(DeleteObjectRequest.class);

        service.deleteFile("");

        verify(s3Client).deleteObject(captor.capture());
        assertThat(captor.getValue().key())
                .as("empty key must be forwarded to the SDK unchanged — no service-level guard exists")
                .isEmpty();
    }

    @Test
    @DisplayName("buildPublicUrl appends literal 'null' when key is null in enabled mode — no service-level guard, behaviour pinned")
    void should_appendLiteralNull_when_keyIsNullOnBuildPublicUrlEnabled() {
        // buildPublicUrl has no null/empty-key guard in enabled mode: it returns
        // publicUrlPrefix + "/" + key. A null key is String-concatenated to the literal
        // "null" (no NPE). Pin this so a future null-guard addition is a deliberate,
        // test-visible green→red flip rather than a silent behaviour change.
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        String url = service.buildPublicUrl(null);

        assertThat(url)
                .as("null key concatenates to the literal 'null' — no service-level guard exists")
                .isEqualTo("https://pub.example.r2.dev/null");
    }

    @Test
    @DisplayName("buildPublicUrl yields a trailing-slash URL when key is empty in enabled mode — no service-level guard, behaviour pinned")
    void should_yieldTrailingSlashUrl_when_keyIsEmptyOnBuildPublicUrlEnabled() {
        // An empty key produces publicUrlPrefix + "/" + "" = ".../". Pin this boundary so a
        // future guard (e.g. rejecting blank keys) is a visible, deliberate change.
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        String url = service.buildPublicUrl("");

        assertThat(url)
                .as("empty key concatenates to a bare trailing-slash URL — no service-level guard exists")
                .isEqualTo("https://pub.example.r2.dev/");
    }

    // ── Fix 10 — disabled-mode uploadFile return shape ────────────────────────

    @Test
    @DisplayName("returns disabled-mode response with empty URL when R2 is disabled — uploadFile is no-op, buildPublicUrl returns empty")
    void should_returnEmptyUrl_when_r2IsDisabledOnUploadFile() {
        // Arrange
        R2StorageService disabledService = new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger);
        ByteArrayInputStream content = new ByteArrayInputStream(PAYLOAD);

        // Act — uploadFile is void; the disabled-mode contract is: no S3 interaction,
        // stream untouched. buildPublicUrl on the same disabled instance returns empty.
        disabledService.uploadFile(KEY, content, PAYLOAD.length, CONTENT_TYPE);
        String url = disabledService.buildPublicUrl(KEY);

        // Assert — disabled-mode shape
        verifyNoInteractions(s3Client);
        assertThat(content.available())
                .as("stream must be untouched in disabled mode")
                .isEqualTo(PAYLOAD.length);
        assertThat(url)
                .as("buildPublicUrl must return empty string when R2 is disabled")
                .isEmpty();
    }

    // ── Phase 268 D2 — extractKeyFromPublicUrl (inverse of buildPublicUrl) ────

    @Test
    @DisplayName("extractKeyFromPublicUrl recovers the key when the URL carries the configured prefix")
    void should_recoverKey_when_urlCarriesConfiguredPrefix() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        Optional<String> key = service.extractKeyFromPublicUrl("https://pub.example.r2.dev/portfolio/salons/s1/photo.jpg");

        assertThat(key).contains("portfolio/salons/s1/photo.jpg");
    }

    @Test
    @DisplayName("extractKeyFromPublicUrl round-trips with buildPublicUrl")
    void should_roundTrip_when_extractingAKeyBuildPublicUrlProduced() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        String builtUrl = service.buildPublicUrl(KEY);

        Optional<String> extracted = service.extractKeyFromPublicUrl(builtUrl);

        assertThat(extracted).contains(KEY);
    }

    @Test
    @DisplayName("extractKeyFromPublicUrl returns empty — the D2 safety guard — for a URL from a foreign host")
    void should_returnEmpty_when_urlLacksConfiguredPrefix() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        Optional<String> key = service.extractKeyFromPublicUrl("https://evil.example.com/portfolio/salons/s1/photo.jpg");

        assertThat(key).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "https://pub.example.r2.dev//abs/path.jpg",
            "https://pub.example.r2.dev/avatars/../secrets/x.jpg",
            "https://pub.example.r2.dev/avatars/u/x.jpg?token=1",
            "https://pub.example.r2.dev/avatars/u/x.jpg#frag",
            "https://pub.example.r2.dev/avatars/u\\x.jpg",
            "https://pub.example.r2.dev.evil.com/avatars/u/x.jpg"})
    @DisplayName("extractKeyFromPublicUrl rejects absolute paths, traversal, query/fragment, backslashes and look-alike hosts")
    void should_returnEmpty_when_urlRemainderIsNotAPlainRelativeKey(String url) {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        assertThat(service.extractKeyFromPublicUrl(url)).isEmpty();
    }

    @Test
    @DisplayName("extractKeyFromPublicUrl returns empty for a null URL")
    void should_returnEmpty_when_urlIsNull() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        Optional<String> key = service.extractKeyFromPublicUrl(null);

        assertThat(key).isEmpty();
    }

    @Test
    @DisplayName("extractKeyFromPublicUrl returns empty for a malformed value that merely CONTAINS the prefix "
            + "mid-string rather than starting with it")
    void should_returnEmpty_when_prefixIsNotAtTheStart() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        Optional<String> key = service.extractKeyFromPublicUrl(
                "https://evil.example.com/redirect?to=" + PUBLIC_URL + "/portfolio/salons/s1/photo.jpg");

        assertThat(key).isEmpty();
    }

    @Test
    @DisplayName("extractKeyFromPublicUrl returns empty when the URL is exactly the bare prefix with nothing after it")
    void should_returnEmpty_when_urlIsBarePrefixWithNoRemainder() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        Optional<String> key = service.extractKeyFromPublicUrl(PUBLIC_URL + "/");

        assertThat(key).isEmpty();
    }

    @Test
    @DisplayName("extractKeyFromPublicUrl returns empty when R2 is disabled, regardless of the URL")
    void should_returnEmpty_when_r2Disabled() {
        R2StorageService service = new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger);

        Optional<String> key = service.extractKeyFromPublicUrl(PUBLIC_URL + "/some/key.jpg");

        assertThat(key).isEmpty();
    }

    // ── Phase 268 perf follow-up — deleteFiles (batched delete) ───────────────

    @Test
    @DisplayName("deleteFiles returns an empty set and never touches S3 for an empty key collection")
    void should_returnEmptySet_when_deleteFilesCalledWithNoKeys() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        Set<String> failed = service.deleteFiles(List.of());

        assertThat(failed).isEmpty();
        verifyNoInteractions(s3Client);
    }

    @Test
    @DisplayName("deleteFiles returns an empty set without S3 interaction when R2 is disabled")
    void should_returnEmptySet_when_deleteFilesCalledWithR2Disabled() {
        R2StorageService service = new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger);

        Set<String> failed = service.deleteFiles(List.of("a", "b"));

        assertThat(failed).isEmpty();
        verifyNoInteractions(s3Client);
    }

    @Test
    @DisplayName("deleteFiles issues ONE DeleteObjects call carrying every key when all keys fit in a single chunk")
    void should_issueSingleDeleteObjectsCall_when_deleteFilesCalledWithFewKeys() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        ArgumentCaptor<DeleteObjectsRequest> captor = ArgumentCaptor.forClass(DeleteObjectsRequest.class);
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenReturn(DeleteObjectsResponse.builder().build());

        Set<String> failed = service.deleteFiles(List.of("k-a", "k-b", "k-c"));

        assertThat(failed).isEmpty();
        verify(s3Client, times(1)).deleteObjects(captor.capture());
        DeleteObjectsRequest request = captor.getValue();
        assertThat(request.bucket()).isEqualTo(BUCKET);
        assertThat(request.delete().objects())
                .extracting(ObjectIdentifier::key)
                .containsExactlyInAnyOrder("k-a", "k-b", "k-c");
    }

    @Test
    @DisplayName("deleteFiles maps S3's per-key Errors back to the returned failed-key set")
    void should_mapPerKeyErrors_when_deleteObjectsReportsPartialFailure() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenReturn(DeleteObjectsResponse.builder()
                        .errors(S3Error.builder().key("k-b").code("AccessDenied").build())
                        .build());

        Set<String> failed = service.deleteFiles(List.of("k-a", "k-b", "k-c"));

        assertThat(failed).containsExactly("k-b");
    }

    @Test
    @DisplayName("deleteFiles reports every key in a chunk as failed, without throwing, when the whole "
            + "DeleteObjects round-trip throws S3Exception")
    void should_reportAllKeysFailed_when_deleteObjectsThrowsS3Exception() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        S3Exception sdkException = (S3Exception) S3Exception.builder().message("fail").build();
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenThrow(sdkException);

        Set<String> failed = service.deleteFiles(List.of("k-a", "k-b"));

        assertThat(failed).containsExactlyInAnyOrder("k-a", "k-b");
    }

    @Test
    @DisplayName("deleteFiles reports every key in a chunk as failed, without throwing, when the whole "
            + "DeleteObjects round-trip throws SdkClientException")
    void should_reportAllKeysFailed_when_deleteObjectsThrowsSdkClientException() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        SdkClientException sdkException = SdkClientException.builder().message("network down").build();
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenThrow(sdkException);

        Set<String> failed = service.deleteFiles(List.of("k-a", "k-b"));

        assertThat(failed).containsExactlyInAnyOrder("k-a", "k-b");
    }

    @Test
    @DisplayName("deleteFiles chunks at the 1000-key S3 DeleteObjects limit — 1500 keys become two calls")
    void should_chunkAtOneThousandKeys_when_deleteFilesCalledWithMoreThanTheLimit() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        List<String> keys = IntStream.range(0, 1500)
                .mapToObj(i -> "key-" + i)
                .toList();
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenReturn(DeleteObjectsResponse.builder().build());
        ArgumentCaptor<DeleteObjectsRequest> captor = ArgumentCaptor.forClass(DeleteObjectsRequest.class);

        Set<String> failed = service.deleteFiles(keys);

        assertThat(failed).isEmpty();
        verify(s3Client, times(2)).deleteObjects(captor.capture());
        List<DeleteObjectsRequest> requests = captor.getAllValues();
        assertThat(requests.get(0).delete().objects()).hasSize(1000);
        assertThat(requests.get(1).delete().objects()).hasSize(500);
    }

    @Test
    @DisplayName("deleteFiles de-duplicates repeated keys before calling S3")
    void should_deduplicateKeys_when_deleteFilesCalledWithDuplicates() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        ArgumentCaptor<DeleteObjectsRequest> captor = ArgumentCaptor.forClass(DeleteObjectsRequest.class);
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenReturn(DeleteObjectsResponse.builder().build());

        service.deleteFiles(List.of("k-a", "k-a", "k-b"));

        verify(s3Client).deleteObjects(captor.capture());
        assertThat(captor.getValue().delete().objects())
                .extracting(ObjectIdentifier::key)
                .containsExactlyInAnyOrder("k-a", "k-b");
    }

    // ── Re-audit gap fill — chunk-count boundary + cross-chunk failure aggregation ────

    @Test
    @DisplayName("deleteFiles issues exactly ONE DeleteObjects call for exactly 1000 keys — the chunk-size "
            + "boundary itself, not just a count comfortably under or over it")
    void should_issueSingleCall_when_deleteFilesCalledWithExactlyOneThousandKeys() {
        // A loop bound off by one (e.g. `i <= size` instead of `i < size`) would slip an extra,
        // empty chunk in at exactly the boundary and go undetected by the existing 1500-key test,
        // which only proves the FIRST chunk caps at 1000 — it never proves 1000 alone stays ONE call.
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        List<String> keys = IntStream.range(0, 1000).mapToObj(i -> "key-" + i).toList();
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenReturn(DeleteObjectsResponse.builder().build());

        Set<String> failed = service.deleteFiles(keys);

        assertThat(failed).isEmpty();
        verify(s3Client, times(1)).deleteObjects(any(DeleteObjectsRequest.class));
    }

    @Test
    @DisplayName("deleteFiles issues exactly TWO DeleteObjects calls for 1001 keys — one key past the "
            + "boundary already forces a second, near-empty chunk")
    void should_issueTwoCalls_when_deleteFilesCalledWithOneThousandAndOneKeys() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        List<String> keys = IntStream.range(0, 1001).mapToObj(i -> "key-" + i).toList();
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenReturn(DeleteObjectsResponse.builder().build());
        ArgumentCaptor<DeleteObjectsRequest> captor = ArgumentCaptor.forClass(DeleteObjectsRequest.class);

        Set<String> failed = service.deleteFiles(keys);

        assertThat(failed).isEmpty();
        verify(s3Client, times(2)).deleteObjects(captor.capture());
        List<DeleteObjectsRequest> requests = captor.getAllValues();
        assertThat(requests.get(0).delete().objects()).hasSize(1000);
        assertThat(requests.get(1).delete().objects()).hasSize(1);
    }

    @Test
    @DisplayName("deleteFiles aggregates failed keys ACROSS chunks — a failure reported by chunk 1 does "
            + "not get overwritten by chunk 2's own (different) failure")
    void should_aggregateFailedKeysAcrossChunks_when_bothChunksReportDifferentFailures() {
        // Guards against `failedKeys = deleteChunk(chunk)` (overwrite) silently replacing the
        // intended `failedKeys.addAll(deleteChunk(chunk))` (accumulate) — every other failure test
        // in this class uses a single chunk, so none of them can observe that regression; only a
        // multi-chunk run where EACH chunk independently reports a failure can.
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        List<String> keys = IntStream.range(0, 1001).mapToObj(i -> "key-" + i).toList();
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenReturn(
                        DeleteObjectsResponse.builder()
                                .errors(S3Error.builder().key("key-500").code("AccessDenied").build())
                                .build(),
                        DeleteObjectsResponse.builder()
                                .errors(S3Error.builder().key("key-1000").code("AccessDenied").build())
                                .build());

        Set<String> failed = service.deleteFiles(keys);

        assertThat(failed)
                .as("both chunk-1's and chunk-2's reported failures must survive in the final set")
                .containsExactlyInAnyOrder("key-500", "key-1000");
    }

    // ── Phase 417 — edge-cache purge on deleteFiles ──────────────────────────

    @Test
    @DisplayName("deleteFiles purges the public URLs of the successfully deleted keys only")
    @SuppressWarnings("unchecked")
    void should_purgeOnlyDeletedKeysPublicUrls_when_deleteFilesPartiallyFails() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenReturn(DeleteObjectsResponse.builder()
                        .errors(S3Error.builder().key("k-b").code("AccessDenied").build())
                        .build());
        ArgumentCaptor<Collection<String>> urls = ArgumentCaptor.forClass(Collection.class);

        service.deleteFiles(List.of("k-a", "k-b", "k-c"));

        verify(purger).purgeUrls(urls.capture());
        assertThat(urls.getValue()).containsExactlyInAnyOrder(PUBLIC_URL + "/k-a", PUBLIC_URL + "/k-c");
    }

    @ParameterizedTest
    @ValueSource(classes = {S3Exception.class, SdkClientException.class})
    @DisplayName("deleteFiles: outcome unknown (the call throws) purges every URL and returns every key as failed")
    @SuppressWarnings("unchecked")
    void should_purgeAllAndReturnAllFailed_when_deleteOutcomeUnknown(Class<? extends RuntimeException> type) {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);
        RuntimeException failure = type == S3Exception.class
                ? (S3Exception) S3Exception.builder().message("fail").build()
                : SdkClientException.builder().message("down").build();
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenThrow(failure);
        ArgumentCaptor<Collection<String>> urls = ArgumentCaptor.forClass(Collection.class);

        Set<String> failed = service.deleteFiles(List.of("k-a", "k-b"));

        assertThat(failed).containsExactlyInAnyOrder("k-a", "k-b");
        verify(purger).purgeUrls(urls.capture());
        assertThat(urls.getValue()).containsExactlyInAnyOrder(PUBLIC_URL + "/k-a", PUBLIC_URL + "/k-b");
    }

    @Test
    @DisplayName("deleteFiles never calls the purger when R2 is disabled")
    void should_neverCallPurger_when_deleteFilesCalledWithR2Disabled() {
        R2StorageService service = new R2StorageService(Optional.empty(), BUCKET, PUBLIC_URL, purger);

        service.deleteFiles(List.of("k-a", "k-b"));

        verifyNoInteractions(purger);
    }

    @Test
    @DisplayName("deleteFile (single, never-served blob discard) never purges the edge cache")
    void should_neverPurge_when_deleteFileCalled() {
        R2StorageService service = new R2StorageService(Optional.of(s3Client), BUCKET, PUBLIC_URL, purger);

        service.deleteFile(KEY);

        verify(s3Client).deleteObject(any(DeleteObjectRequest.class));
        verifyNoInteractions(purger);
    }
}
