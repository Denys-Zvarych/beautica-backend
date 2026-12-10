package com.beautica.media.service;

import com.beautica.common.exception.BusinessException;
import com.beautica.common.observability.ExternalCallFailure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Error;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Phase 622 (MED-66, D7) — the Cloudflare R2 client for the PRIVATE client-note bucket. Built by
 * {@link com.beautica.config.PrivateS3Config} with its own credentials (one token per bucket) and its own
 * {@link S3Presigner}; it is deliberately NOT a second {@code S3Client} bean (that would make the public
 * {@code R2StorageService}'s {@code Optional<S3Client>} ambiguous).
 *
 * <p>Objects are stored WITHOUT a public {@code Cache-Control} and read only through presigned URLs, so there is no
 * edge cache to purge. Keys embed note ids and are never logged. {@link #disabled()} is the stub used when
 * {@code app.cloudflare-r2.enabled=false}: writes and deletes are no-ops with a WARN, and {@link #presignGet} returns a
 * placeholder URL on the reserved {@code .invalid} TLD, so local runs and CI boot without credentials.
 */
@Slf4j
public class PrivateR2StorageService implements PrivateBlobStorage, AutoCloseable {

    private static final String SERVICE = "r2-private";
    private static final String UPLOAD_FAILED_MESSAGE = "Failed to upload file to private media storage";
    private static final String DISABLED_SUFFIX = " — private R2 is disabled; no-op";
    private static final String DISABLED_URL_PREFIX = "https://private-r2-disabled.invalid/";
    private static final int MAX_BATCH_DELETE_KEYS = 1000;

    private final S3Client s3Client;
    private final S3Presigner presigner;
    private final String bucket;

    public PrivateR2StorageService(S3Client s3Client, S3Presigner presigner, String bucket) {
        this.s3Client = s3Client;
        this.presigner = presigner;
        this.bucket = bucket;
    }

    /** The stub mode: no client, no presigner. */
    public static PrivateR2StorageService disabled() {
        log.warn("PrivateR2StorageService disabled — put/delete are no-ops, presignGet returns a placeholder URL");
        return new PrivateR2StorageService(null, null, "");
    }

    @Override
    public boolean isEnabled() {
        return s3Client != null;
    }

    @Override
    public void put(String key, byte[] bytes, int length, String contentType) {
        java.util.Objects.checkFromIndexSize(0, length, bytes.length);
        if (!isEnabled()) {
            log.warn("put(key=[key omitted], size={}B){}", length, DISABLED_SUFFIX);
            return;
        }
        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(bucket).key(key).contentType(contentType).contentLength((long) length)
                .cacheControl("private, no-store")
                .build();
        try {
            s3Client.putObject(request, RequestBody.fromContentProvider(
                    () -> new java.io.ByteArrayInputStream(bytes, 0, length), length, contentType));
        } catch (S3Exception | SdkClientException ex) {
            failure("upload", ex);
            throw new BusinessException(HttpStatus.BAD_GATEWAY, UPLOAD_FAILED_MESSAGE);
        }
    }

    @Override
    public Set<String> deleteFiles(Collection<String> keys) {
        if (keys.isEmpty()) {
            return Set.of();
        }
        if (!isEnabled()) {
            log.warn("deleteFiles(count={}){}", keys.size(), DISABLED_SUFFIX);
            return Set.of();
        }
        List<String> distinct = keys.stream().distinct().toList();
        Set<String> failed = new HashSet<>();
        for (int i = 0; i < distinct.size(); i += MAX_BATCH_DELETE_KEYS) {
            failed.addAll(deleteChunk(distinct.subList(i, Math.min(i + MAX_BATCH_DELETE_KEYS, distinct.size()))));
        }
        return failed;
    }

    private Set<String> deleteChunk(List<String> chunk) {
        List<ObjectIdentifier> ids = new ArrayList<>(chunk.size());
        chunk.forEach(key -> ids.add(ObjectIdentifier.builder().key(key).build()));
        DeleteObjectsRequest request = DeleteObjectsRequest.builder()
                .bucket(bucket).delete(Delete.builder().objects(ids).quiet(false).build()).build();
        try {
            DeleteObjectsResponse response = s3Client.deleteObjects(request);
            if (response.errors() == null || response.errors().isEmpty()) {
                return Set.of();
            }
            ExternalCallFailure.of(SERVICE, "batch_delete").http(HttpStatus.OK.value())
                    .reason(response.errors().get(0).code())
                    .detail(response.errors().size() + " of " + chunk.size() + " keys failed").log(log);
            return response.errors().stream().map(S3Error::key).collect(Collectors.toSet());
        } catch (S3Exception | SdkClientException ex) {
            failure("batch_delete", ex);
            return new HashSet<>(chunk);
        }
    }

    @Override
    public String presignGet(String key, Duration ttl) {
        if (!isEnabled()) {
            return DISABLED_URL_PREFIX + key;
        }
        GetObjectPresignRequest request = GetObjectPresignRequest.builder()
                .signatureDuration(ttl)
                .getObjectRequest(GetObjectRequest.builder().bucket(bucket).key(key).build())
                .build();
        return presigner.presignGetObject(request).url().toString();
    }

    @Override
    public void close() {
        if (isEnabled()) {
            presigner.close();
            s3Client.close();
        }
    }

    private static void failure(String op, SdkException ex) {
        ExternalCallFailure failure = ExternalCallFailure.of(SERVICE, op);
        if (ex instanceof S3Exception s3) {
            String code = s3.awsErrorDetails() == null ? null : s3.awsErrorDetails().errorCode();
            failure = failure.http(s3.statusCode()).reason(code == null ? "http_" + s3.statusCode() : code);
        } else {
            failure = failure.reason(ExternalCallFailure.transportReason(ex))
                    .detail(ExternalCallFailure.rootCauseName(ex));
        }
        failure.log(log, ex);
    }
}
