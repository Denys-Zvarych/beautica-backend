package com.beautica.clientnote.service;

import com.beautica.clientnote.repository.ClientNoteRepository;
import com.beautica.media.service.AfterCommitBlobPurger;
import com.beautica.media.service.MediaService;
import com.beautica.media.service.MediaService.SniffedUpload;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ServiceUnavailableMessages;
import com.beautica.media.service.PrivateBlobPurgeQueue;
import com.beautica.media.service.PrivateBlobStorage;
import org.springframework.http.HttpStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Phase 622 (D7, MED-66) — the photo side of a client note: validates uploads through the SHARED media gate
 * ({@link MediaService#sniffAndValidate}: MED-13/40/42, 5 MB), writes them to the PRIVATE bucket under
 * {@code client-notes/<noteId>/<uuid>.<ext>} (server-generated, never a client file name), and discards or purges blobs.
 * Keys are never logged (they embed note ids).
 */
@Slf4j
@Component
@RequiredArgsConstructor
class ClientNotePhotoStore {

    static final String KEY_PREFIX = "client-notes/";
    private static final String PURGE_CONTEXT = "client-note";

    private final MediaService mediaService;
    private final PrivateBlobStorage storage;
    private final AfterCommitBlobPurger purger;
    private final PrivateBlobPurgeQueue purgeQueue;
    private final ClientNoteRepository repository;

    /** One stored blob: the key, its detected MIME and the stored size. */
    record Stored(String key, String contentType, int sizeBytes) {
    }

    /**
     * Photo uploads are impossible while the private bucket is off (local / staging without private credentials): a
     * 503 with the same allow-listed message the public media upload uses, before any file is read.
     */
    void requireEnabled() {
        if (!storage.isEnabled()) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                    ServiceUnavailableMessages.MEDIA_STORAGE_NOT_CONFIGURED);
        }
    }

    /** The shared media gate for ONE file (MED-13/40/42, 5 MB): stores nothing, throws the portfolio-add 400s. */
    SniffedUpload validate(MultipartFile file) {
        return mediaService.sniffAndValidate(file);
    }

    Stored put(UUID noteId, SniffedUpload upload) {
        String key = KEY_PREFIX + noteId + "/" + UUID.randomUUID() + "." + upload.extension();
        storage.put(key, upload.array(), upload.length(), upload.mime());
        return new Stored(key, upload.mime(), upload.length());
    }

    /**
     * After a FAILED add: deletes the uploaded blob unless a committed row references it. A rollback before the insert leaves no row, but a
     * failure at commit is ambiguous, so a key a row already points at is kept (an orphan is recoverable, a deleted
     * live photo is not). Never throws.
     */
    void discardUnlessReferenced(String key) {
        discardUnlessReferenced(List.of(key));
    }

    private void discardUnlessReferenced(Collection<String> keys) {
        List<String> unreferenced = new ArrayList<>();
        for (String key : keys) {
            try {
                if (!repository.existsPhotoKey(key)) {
                    unreferenced.add(key);
                }
            } catch (RuntimeException ex) {
                log.warn("Client-note blob discard: reference check failed; key kept ({})",
                        ex.getClass().getSimpleName());
            }
        }
        if (unreferenced.isEmpty()) {
            return;
        }
        boolean enqueued = enqueueForRetry(unreferenced);
        try {
            Set<String> failed = storage.deleteFiles(unreferenced);
            if (enqueued) {
                completeQuietly(PrivateBlobPurgeQueue.keysMinus(unreferenced, failed));
            }
        } catch (RuntimeException ex) {
            log.warn("Client-note blob discard failed; blobs orphaned (keyCount={}): {}", unreferenced.size(),
                    ex.getClass().getSimpleName());
        }
    }

    /** Phase 627 (D15): durable retry row first, so a failed direct delete is retried by the job. Never throws. */
    private boolean enqueueForRetry(Collection<String> keys) {
        try {
            purgeQueue.enqueueStandalone(keys);
            return true;
        } catch (RuntimeException ex) {
            log.warn("Client-note blob discard: enqueue failed; deleting directly (keyCount={}): {}", keys.size(),
                    ex.getClass().getSimpleName());
            return false;
        }
    }

    private void completeQuietly(Collection<String> deleted) {
        try {
            purgeQueue.complete(deleted);
        } catch (RuntimeException ex) {
            log.warn("Client-note blob discard: queue row removal failed; the job will re-delete: {}",
                    ex.getClass().getSimpleName());
        }
    }

    /**
     * Phase 627 (MED-71): records the keys in the durable retry queue INSIDE the caller's transaction (MANDATORY: a
     * non-transactional caller fails loudly), then registers the after-commit fast path; its wrapper drops the queue
     * rows of the keys R2 confirmed. Failed or never-run deletes are retried by {@code PrivateBlobPurgeRetryJob}.
     * Nothing is enqueued or purged on rollback.
     */
    void purgeAfterCommit(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        purgeQueue.enqueue(keys);
        purger.purgeAfterCommit(keys, PURGE_CONTEXT, batch -> {
            Set<String> failed = storage.deleteFiles(batch);
            purgeQueue.complete(PrivateBlobPurgeQueue.keysMinus(batch, failed));
            return failed;
        });
    }
}
