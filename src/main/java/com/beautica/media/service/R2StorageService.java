package com.beautica.media.service;

import com.beautica.common.exception.BusinessException;
import com.beautica.common.observability.ExternalCallFailure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Error;
import software.amazon.awssdk.services.s3.model.S3Exception;

import org.springframework.util.StringUtils;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Thin wrapper around the Cloudflare R2 {@link S3Client} for media uploads.
 *
 * <p><b>Activation:</b> {@link com.beautica.config.S3Config} registers the {@link S3Client}
 * bean only when {@code app.cloudflare-r2.enabled=true}. This service injects
 * {@code Optional<S3Client>} so it can be instantiated in either mode without
 * {@code @Autowired(required=false)} (Spring's recommended replacement is optional
 * injection at the constructor).
 *
 * <p><b>Disabled mode (no-op stub):</b> when the bean is absent (local/test/CI without
 * R2 credentials), every public method short-circuits with a WARN log so the app can
 * still boot and unrelated features still run. The startup log line records which mode
 * is active so operators can confirm intent from the boot log without scanning
 * property files — mirrors {@code FirebaseConfig}'s no-op-bean discipline.
 *
 * <p><b>Exception translation:</b> raw SDK exceptions ({@link S3Exception},
 * {@link SdkClientException}) are translated into {@link BusinessException} with HTTP
 * 502 ({@code BAD_GATEWAY}) so the global error handler returns a clean structured
 * response. The exception cause carries the original SDK error for log inspection;
 * the user-visible message never echoes SDK internals.
 */
@Slf4j
@Service
public class R2StorageService {

    private static final String UPLOAD_FAILED_MESSAGE = "Failed to upload file to media storage";
    private static final String DELETE_FAILED_MESSAGE = "Failed to delete file from media storage";
    private static final String SERVICE = "r2";
    private static final String DISABLED_SUFFIX = " — R2 is disabled; no-op";

    /**
     * Phase 417 — {@code Cache-Control} sent on every upload:
     * <ul>
     *   <li><b>Browser window 1 day</b> ({@code max-age=86400}) — cannot be purged remotely, so it is kept short.</li>
     *   <li><b>Edge window 7 days</b> ({@code s-maxage=604800}) — closed early by {@link CloudflareCachePurger}, which
     *       {@link #deleteFiles} calls for every deleted key; if that purge fails, a deleted object is served from
     *       the edge for at most 7 days.</li>
     *   <li>{@code immutable} — relies on the {@code MediaService#buildKey} uniqueness invariant: every upload gets
     *       a never-reused key (prefix + epoch millis + random UUID) and objects are never overwritten. If a key is
     *       ever reused for different bytes, this header must not be sent for that key.</li>
     * </ul>
     */
    static final String IMMUTABLE_CACHE_CONTROL = "public, max-age=86400, s-maxage=604800, immutable";

    /** S3 {@code DeleteObjects} accepts at most this many keys per request. */
    private static final int MAX_BATCH_DELETE_KEYS = 1000;

    private final Optional<S3Client> s3Client;
    private final String bucketName;
    private final String publicUrlPrefix;
    private final boolean r2Enabled;
    private final CloudflareCachePurger cachePurger;

    /**
     * @param s3Client  optional {@link S3Client}; {@link Optional#empty()} when
     *                  {@code app.cloudflare-r2.enabled=false}
     * @param bucketName R2 bucket name; may be blank in disabled mode
     * @param publicUrl  base public URL for the bucket (e.g. {@code https://pub.<hash>.r2.dev});
     *                   may be blank in disabled mode; trailing slash is stripped defensively
     *                   to prevent {@code https://pub.x.r2.dev//uuid} double-slash URLs
     * @param cachePurger edge-cache purge for deleted keys (phase 417); a no-op when not configured
     */
    public R2StorageService(
            Optional<S3Client> s3Client,
            @Value("${app.cloudflare-r2.bucket:}") String bucketName,
            @Value("${app.cloudflare-r2.public-url:}") String publicUrl,
            CloudflareCachePurger cachePurger
    ) {
        this.s3Client = s3Client;
        this.cachePurger = cachePurger;
        this.bucketName = bucketName;
        this.publicUrlPrefix = stripTrailingSlash(publicUrl);
        this.r2Enabled = s3Client.isPresent();

        if (r2Enabled) {
            if (!StringUtils.hasText(bucketName)) {
                throw new IllegalStateException("R2 is enabled but app.cloudflare-r2.bucket is blank");
            }
            if (!StringUtils.hasText(publicUrlPrefix)) {
                throw new IllegalStateException("R2 is enabled but app.cloudflare-r2.public-url is blank");
            }
            log.info("R2StorageService enabled — uploads will be sent to Cloudflare R2");
        } else {
            log.warn("R2StorageService disabled — uploadFile/deleteFile are no-ops, "
                    + "buildPublicUrl returns empty string");
        }
    }

    /** {@code true} when a real {@link S3Client} is wired (R2 enabled). */
    public boolean isEnabled() {
        return r2Enabled;
    }

    /**
     * Uploads an object to the configured R2 bucket.
     *
     * <p><b>Disabled mode:</b> logs WARN and returns immediately without touching
     * the input stream or throwing — callers must treat a successful return as
     * "best effort, may have been suppressed". This keeps local/test profiles
     * runnable without R2 credentials.
     *
     * @param key            R2 object key (server-generated UUID — caller's responsibility)
     * @param content        upload payload stream (caller owns the stream lifecycle)
     * @param contentLength  payload size in bytes; must match the stream exactly
     * @param contentType    MIME type detected by the caller (never the raw client header)
     * @throws BusinessException when the R2 request fails (HTTP 502); cause carries
     *                           the original {@link S3Exception} / {@link SdkClientException}
     */
    public void uploadFile(String key, InputStream content, long contentLength, String contentType) {
        uploadFile(key, content, contentLength, contentType, IMMUTABLE_CACHE_CONTROL);
    }

    /**
     * Phase 615 — uploads an already-validated in-memory image ({@code RequestBody.fromContentProvider} over the array:
     * no copy, no stream wrapping, the length is the array length). Same {@code Cache-Control}, disabled-mode and failure contract as
     * {@link #uploadFile(String, InputStream, long, String)}.
     */
    public void uploadFile(String key, byte[] bytes, String contentType) {
        uploadFile(key, bytes, bytes.length, contentType);
    }

    /**
     * The single implementation behind the byte-array uploads: uploads {@code bytes[0, length)} without copying (the
     * array may carry trailing slack after in-place metadata stripping).
     */
    public void uploadFile(String key, byte[] bytes, int length, String contentType) {
        java.util.Objects.checkFromIndexSize(0, length, bytes.length);
        if (!r2Enabled) {
            log.warn("uploadFile(key=[key omitted], size={}B){}", length, DISABLED_SUFFIX);
            return;
        }
        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(bucketName)
                .key(key)
                .contentType(contentType)
                .contentLength((long) length)
                .cacheControl(IMMUTABLE_CACHE_CONTROL)
                .build();
        try {
            // No defensive copy (RequestBody.fromBytes clones; fromBytesDirect is private in SDK 2.44.4): the
            // validated array is request-private and never mutated, so a provider over it is safe and re-readable.
            s3Client.get().putObject(request, RequestBody.fromContentProvider(
                    () -> new java.io.ByteArrayInputStream(bytes, 0, length), length, contentType));
        } catch (S3Exception | SdkClientException ex) {
            r2Failure("upload", ex);
            throw new BusinessException(HttpStatus.BAD_GATEWAY, UPLOAD_FAILED_MESSAGE);
        }
    }

    /**
     * B539 — {@link #uploadFile(String, InputStream, long, String)} with an explicit {@code Cache-Control}, for a
     * caller whose keys carry their own content hash (category icons: {@code public, max-age=31536000, immutable}).
     * Same disabled-mode and failure contract.
     *
     * @param cacheControl the {@code Cache-Control} value stored on the object; a fixed constant, never caller input
     */
    public void uploadFile(String key, InputStream content, long contentLength, String contentType,
                           String cacheControl) {
        if (!r2Enabled) {
            // Key encodes the user UUID — omit from WARN log to avoid PII in log aggregators.
            log.warn("uploadFile(key=[key omitted], size={}B){}", contentLength, DISABLED_SUFFIX);
            return;
        }

        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(bucketName)
                .key(key)
                .contentType(contentType)
                .contentLength(contentLength)
                .cacheControl(cacheControl)
                .build();

        try {
            s3Client.get().putObject(request, RequestBody.fromInputStream(content, contentLength));
        } catch (S3Exception | SdkClientException ex) {
            // Key encodes the user UUID — never logged (phase 441 template: no key field).
            r2Failure("upload", ex);
            throw new BusinessException(HttpStatus.BAD_GATEWAY, UPLOAD_FAILED_MESSAGE);
        }
    }

    /**
     * Deletes an object from the configured R2 bucket by its stored key.
     *
     * <p><b>Disabled mode:</b> logs WARN and returns immediately. Callers should
     * still issue the delete request so production behaviour is unchanged when
     * the feature flag flips.
     *
     * @param key R2 object key as stored in {@code media_files.r2_key}
     * @throws BusinessException when the R2 request fails (HTTP 502); cause carries
     *                           the original SDK exception
     */
    public void deleteFile(String key) {
        if (!r2Enabled) {
            // Key encodes the user UUID — omit from WARN log to avoid PII in log aggregators.
            log.warn("deleteFile(key=[key omitted]){}", DISABLED_SUFFIX);
            return;
        }

        DeleteObjectRequest request = DeleteObjectRequest.builder()
                .bucket(bucketName)
                .key(key)
                .build();

        try {
            s3Client.get().deleteObject(request);
        } catch (S3Exception | SdkClientException ex) {
            // Key encodes the user UUID — never logged (phase 441 template: no key field).
            r2Failure("delete", ex);
            throw new BusinessException(HttpStatus.BAD_GATEWAY, DELETE_FAILED_MESSAGE);
        }
    }

    /**
     * Batch-deletes multiple objects from the configured R2 bucket in as few HTTP round-trips
     * as S3's {@code DeleteObjects} API allows — a single request accepts up to {@value
     * #MAX_BATCH_DELETE_KEYS} keys, so a larger input is chunked at that limit.
     *
     * <p><b>Backs {@code MediaService#sweepBlobs}</b> (Phase 268 perf follow-up). The sweep
     * previously called {@link #deleteFile(String)} once per key — a salon with dozens of
     * portfolio photos meant dozens of sequential R2 round-trips inside a teardown sweep
     * that runs synchronously after the deletion transaction commits.
     *
     * <p><b>Never throws for a delete failure, partial or total</b> — this is the load-bearing
     * contract difference from {@link #deleteFile(String)}. {@code DeleteObjects} reports a
     * per-key failure in its response body (an {@code Errors} entry), not as an exception, so
     * those keys are simply collected into the returned set. A whole-chunk transport failure
     * ({@link S3Exception} / {@link SdkClientException} — e.g. the request itself never
     * reached R2) is likewise absorbed here and every key in that chunk is reported back as
     * failed, so a caller that already treats "key present in the returned set" as "log and
     * move on, drop the DB pointer regardless" needs no separate handling for a transport-level
     * failure versus a reported per-key one.
     *
     * <p><b>Disabled mode:</b> logs WARN (key count only, no keys) and returns an empty set,
     * mirroring {@link #deleteFile(String)}'s no-op contract. Nothing is purged.
     *
     * <p><b>Edge-cache purge (phase 417):</b> after the deletes, the public URLs of the keys that were
     * actually deleted (requested minus returned-failed) go to {@link CloudflareCachePurger#purgeUrls},
     * which never throws. Phase 771 (D7): when the {@code DeleteObjects} call itself throws, nobody knows whether the
     * objects are gone, so their URLs are purged as well (they are still returned as failed); only a per-key refusal in
     * R2's answer purges nothing. This is the single purge choke point: every once-served blob is deleted through
     * here. {@link #deleteFile(String)} deliberately does NOT purge — its only caller discards a freshly
     * uploaded, never-referenced (so never-served) blob on the request thread.
     *
     * @param keys R2 object keys to delete; duplicates are removed before chunking, order is
     *             not preserved in the returned set, an empty input is a no-op
     * @return the subset of {@code keys} that could not be deleted (never {@code null}); empty
     *         when every key was deleted or R2 is disabled
     */
    public Set<String> deleteFiles(Collection<String> keys) {
        if (keys.isEmpty()) {
            return Set.of();
        }
        if (!r2Enabled) {
            // Keys may encode entity UUIDs — omit from WARN log to avoid PII in log aggregators.
            log.warn("deleteFiles(count={}){}", keys.size(), DISABLED_SUFFIX);
            return Set.of();
        }

        List<String> distinctKeys = keys.stream().distinct().toList();
        Set<String> failedKeys = new HashSet<>();
        Set<String> refusedKeys = new HashSet<>();
        for (int i = 0; i < distinctKeys.size(); i += MAX_BATCH_DELETE_KEYS) {
            List<String> chunk = distinctKeys.subList(i, Math.min(i + MAX_BATCH_DELETE_KEYS, distinctKeys.size()));
            ChunkResult result = deleteChunk(chunk);
            failedKeys.addAll(result.failed());
            refusedKeys.addAll(result.refused());
        }
        purgeEdgeCache(distinctKeys, refusedKeys);
        return failedKeys;
    }

    /** Purges the public URLs of {@code requested} minus {@code refused}; the purger never throws. */
    private void purgeEdgeCache(List<String> requested, Set<String> refused) {
        List<String> urls = requested.stream()
                .filter(key -> !refused.contains(key))
                .map(this::buildPublicUrl)
                .toList();
        cachePurger.purgeUrls(urls);
    }

    /** Deletes a single chunk (at most {@value #MAX_BATCH_DELETE_KEYS} keys) via one {@code DeleteObjects} call. */
    private ChunkResult deleteChunk(List<String> chunk) {
        List<ObjectIdentifier> objectIds = new ArrayList<>(chunk.size());
        for (String key : chunk) {
            objectIds.add(ObjectIdentifier.builder().key(key).build());
        }
        DeleteObjectsRequest request = DeleteObjectsRequest.builder()
                .bucket(bucketName)
                .delete(Delete.builder().objects(objectIds).quiet(false).build())
                .build();

        try {
            DeleteObjectsResponse response = s3Client.get().deleteObjects(request);
            if (response.errors() == null || response.errors().isEmpty()) {
                return new ChunkResult(Set.of(), Set.of());
            }
            // Phase 441: a per-key rejection inside a 2xx is a provider-reported failure → ERROR (code only, no key).
            ExternalCallFailure.of(SERVICE, "batch_delete").http(HttpStatus.OK.value())
                    .reason(response.errors().get(0).code())
                    .detail(response.errors().size() + " of " + chunk.size() + " keys failed").log(log);
            Set<String> refused = response.errors().stream()
                    .map(S3Error::key)
                    .collect(Collectors.toSet());
            return new ChunkResult(refused, refused);
        } catch (S3Exception | SdkClientException ex) {
            // Chunk keys may encode entity UUIDs — never logged (phase 441 template: no key field).
            r2Failure("batch_delete", ex);
            // Outcome unknown: failed for the caller, but not refused, so still purged.
            return new ChunkResult(new HashSet<>(chunk), Set.of());
        }
    }

    /** {@code failed}: not confirmed deleted. {@code refused}: R2 answered that the object is still there. */
    private record ChunkResult(Set<String> failed, Set<String> refused) {}

    /**
     * Builds a public read URL for the given R2 key.
     *
     * <p><b>Disabled mode:</b> returns an empty string so callers can safely concat
     * without NPE. The empty value is propagated through the {@code r2_url} column
     * unchanged — the caller (Phase 7.5 {@code MediaService}) decides whether an
     * empty URL is an acceptable response in disabled profiles.
     *
     * <p>The constructor strips any trailing slash from the configured {@code public-url}
     * so concatenation never yields {@code https://pub.x.r2.dev//uuid}.
     *
     * @param key R2 object key (server-generated UUID)
     * @return public URL in the form {@code <public-url>/<key>}, or empty string when disabled
     */
    public String buildPublicUrl(String key) {
        if (!r2Enabled) {
            // Key encodes the user UUID — omit from WARN log to avoid PII in log aggregators.
            log.warn("buildPublicUrl(key=[key omitted]){}", DISABLED_SUFFIX);
            return "";
        }
        return publicUrlPrefix + "/" + key;
    }

    /**
     * Inverse of {@link #buildPublicUrl}: recovers the R2 key from a previously-built public URL,
     * or {@link Optional#empty()} when {@code url} cannot possibly be ours.
     *
     * <p>Backs the Phase 268 D2 salon-imagery sweep, where {@code salons.avatar_url} /
     * {@code cover_image_url} store only the public URL (unlike {@code users.avatar_r2_key}, which
     * stores the raw key directly) — the key must be recovered before it can be handed to
     * {@link #deleteFile(String)}.
     *
     * <p><b>Guards, in this exact order — never reordered, never guessed at:</b>
     * <ol>
     *   <li>R2 disabled → empty. No configured prefix to compare against, and nothing to delete
     *       anyway.</li>
     *   <li>{@code publicUrlPrefix} blank → empty. <b>Critical</b>: {@code "".startsWith("")} and
     *       every string's {@code startsWith("/…")} check would otherwise let a blank prefix match
     *       ANY url and misroute its full path as a "key".</li>
     *   <li>{@code url} does not start with {@code publicUrlPrefix + "/"} → empty. A URL that is
     *       not ours (a foreign host, a malformed value, or an attacker-supplied string) must never
     *       be turned into a delete against a guessed key.</li>
     *   <li>The remainder after stripping the prefix is blank → empty. A bare prefix with nothing
     *       after it is not a key.</li>
     *   <li>The remainder starts with {@code /}, contains {@code ..}, {@code ?}, {@code #}, a backslash
     *       or a control character → empty (absolute path / traversal / non-key URL parts).</li>
     * </ol>
     *
     * @param url a previously-stored public URL, possibly {@code null}, blank, foreign, or
     *            malformed
     * @return the recovered R2 key, or empty when {@code url} does not carry the configured prefix
     */
    public Optional<String> extractKeyFromPublicUrl(String url) {
        if (!r2Enabled) {
            return Optional.empty();
        }
        if (!StringUtils.hasText(publicUrlPrefix)) {
            return Optional.empty();
        }
        if (url == null || !url.startsWith(publicUrlPrefix + "/")) {
            return Optional.empty();
        }
        String key = url.substring(publicUrlPrefix.length() + 1);
        if (!StringUtils.hasText(key) || key.startsWith("/") || key.contains("..")
                || key.contains("?") || key.contains("#") || key.contains("\\")
                || key.chars().anyMatch(Character::isISOControl)) {
            // Prefix match proves the host (the prefix is scheme+host[+path]); the remainder must still be a
            // plain relative key — never an absolute path, a traversal, a query/fragment or a control char.
            return Optional.empty();
        }
        return Optional.of(key);
    }

    /**
     * Phase 441 — one ERROR per failed R2 request: HTTP status + S3 error code for an {@link S3Exception}, a transport
     * reason for an {@link SdkClientException}. The SDK exception rides along (its message names the operation and
     * the S3 request id, never the object key or credentials).
     */
    private static void r2Failure(String op, SdkException ex) {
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

    private static String stripTrailingSlash(String url) {
        if (url == null || url.isEmpty()) {
            return "";
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
