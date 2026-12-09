package com.beautica.support;

import com.beautica.media.service.PrivateBlobStorage;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** In-memory {@link PrivateBlobStorage} for ITs: records live keys, presigns a fake URL carrying the TTL. */
public final class InMemoryPrivateBlobStorage implements PrivateBlobStorage {

    private final Map<String, String> contentTypes = new ConcurrentHashMap<>();

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public void put(String key, byte[] bytes, int length, String contentType) {
        contentTypes.put(key, contentType);
    }

    @Override
    public Set<String> deleteFiles(Collection<String> keys) {
        keys.forEach(contentTypes::remove);
        return Set.of();
    }

    @Override
    public String presignGet(String key, Duration ttl) {
        return "https://private.test/" + key + "?X-Amz-Expires=" + ttl.toSeconds() + "&X-Amz-Signature=fake";
    }

    public Set<String> liveKeys() {
        return Set.copyOf(contentTypes.keySet());
    }

    public void clear() {
        contentTypes.clear();
    }
}
