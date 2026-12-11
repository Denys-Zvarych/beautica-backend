package com.beautica.media.service;

import java.time.Duration;
import java.util.Collection;
import java.util.Set;

/**
 * Phase 622 (MED-66, D7) — the PRIVATE object store behind client-note photos: a bucket that is never public, never
 * portfolio, read only through short-lived presigned GET URLs. The production implementation is
 * {@link PrivateR2StorageService}; tests substitute an in-memory fake.
 */
public interface PrivateBlobStorage {

    /** How long a presigned read URL stays valid (MED-66). */
    Duration PRESIGN_TTL = Duration.ofMinutes(15);

    /** {@code true} when a real bucket is wired; {@code false} is the stub mode (no-op writes, placeholder URLs). */
    boolean isEnabled();

    /**
     * Stores {@code bytes[0, length)} under {@code key}.
     *
     * @throws com.beautica.common.exception.BusinessException 502 when the store rejects the write
     */
    void put(String key, byte[] bytes, int length, String contentType);

    /** Deletes {@code keys}; never throws for a delete failure — returns the keys that could not be deleted. */
    Set<String> deleteFiles(Collection<String> keys);

    /** A presigned GET URL for {@code key}, valid for {@code ttl}. */
    String presignGet(String key, Duration ttl);
}
