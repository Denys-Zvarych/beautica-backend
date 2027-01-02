package com.beautica.auth.appcheck;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.security.jwks.JwksHttpSource;
import com.beautica.common.security.jwks.JwksKeyCache;
import com.beautica.common.security.jwks.JwksUnavailableException;
import com.beautica.config.appcheck.AppCheckProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.security.PublicKey;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * B514 (AUTH-54) — Google's App Check signing keys ({@code kid → RSA public key}), fetched from
 * {@code app.auth.app-check.jwks-url} and kept for {@code jwks-cache-ttl} (6 h). B671 moved the fetch/cache logic
 * into {@link JwksKeyCache}; this class pins App Check's options: a FIXED TTL (the response's {@code Cache-Control}
 * is ignored), refetch floor {@code jwks-min-refetch-interval}, stale served for as long as fetches fail. Only a
 * failed fetch with NO key set at all is "unavailable" (→ 503 in ENFORCE). Every failed fetch is an ERROR line of
 * {@link ExternalCallFailure} (phase 786 D10: service {@code app-check}, operation {@code jwks}).
 */
@Component
public class AppCheckJwks {

    private static final Logger log = LoggerFactory.getLogger(AppCheckJwks.class);

    private final JwksKeyCache cache;

    @Autowired
    public AppCheckJwks(RestClient.Builder restClientBuilder, AppCheckProperties properties, Clock clock) {
        this(cacheOf(JwksHttpSource.create(restClientBuilder, properties.getJwksUrl(), "app.auth.app-check",
                properties.getConnectTimeout(), properties.getReadTimeout()), properties, clock));
    }

    /** Test seam: {@code keySource} fetches and parses one key set, throwing on any failure. */
    AppCheckJwks(Supplier<Map<String, PublicKey>> keySource, AppCheckProperties properties, Clock clock) {
        this(cacheOf(() -> JwksKeyCache.Fetched.withoutMaxAge(keySource.get()), properties, clock));
    }

    private AppCheckJwks(JwksKeyCache cache) {
        this.cache = cache;
    }

    private static JwksKeyCache cacheOf(JwksKeyCache.KeySource source, AppCheckProperties properties, Clock clock) {
        return new JwksKeyCache("app-check", source,
                JwksKeyCache.Options.fixedTtl(properties.getJwksCacheTtl(), properties.getJwksMinRefetchInterval())
                        .withLockWait(properties.getConnectTimeout().plus(properties.getReadTimeout()).plusSeconds(1)),
                clock,
                e -> ExternalCallFailure.of("app-check", "jwks").reason(ExternalCallFailure.transportReason(e))
                        .log(log, e));
    }

    /**
     * @return the key for {@code kid}, or empty when Google does not publish it (→ invalid token)
     * @throws AppCheckKeysUnavailableException when no key set could ever be fetched
     */
    public Optional<PublicKey> keyFor(String kid) {
        try {
            return cache.keyFor(kid);
        } catch (JwksUnavailableException e) {
            throw new AppCheckKeysUnavailableException("jwks unavailable");
        }
    }

    /** Test seam: empties the key cache so the next lookup is a cold fetch. */
    void clearCacheForTest() {
        cache.clearForTest();
    }
}
