package com.beautica.config;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.filter.AuthRateLimitFilter;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.ResolvableType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Modifier;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 525 D9 — every per-IP / per-account bucket cache is bounded, and so is their sum: the caches now hold real
 * client addresses, and nothing else limits the total. Reads the real Caffeine cap of every cache bean and of every
 * cache field of the running {@link AuthRateLimitFilter}, each cache once.
 */
@TestPropertySource(properties = {
        // The webhook-reject cache bean exists only with the Telegram channel on.
        "app.telegram.enabled=true",
        "app.telegram.mode=capture",
        "app.telegram.bot-username=BeauticaTestBot",
        "app.telegram.webhook-secret=it-webhook-secret-0123456789abcdef0123456789abcdef0123456789abcdefzz"
})
@DisplayName("Rate-limit bucket caches: every cap and their sum (phase 525 D9)")
class RateLimitBucketCacheSizeIT extends AbstractIntegrationTest {

    private static final int MIN_CACHES = 70;
    private static final long DEFAULT_CAP = 3_000;
    private static final long TELEGRAM_CAP = 10_000;
    private static final long MAX_SUM = 250_000;
    private static final Set<String> TELEGRAM_CACHES =
            Set.of("telegramLinkTokenBuckets", "telegramWebhookRejectBuckets");

    @Autowired
    private ApplicationContext context;

    @Autowired
    private AuthRateLimitFilter filter;

    @Test
    @DisplayName("at least 70 caches, each at most 3,000 (two Telegram caches 10,000), sum at most 250,000")
    void should_boundEveryBucketCache_andTheirSum() {
        Map<Object, String> caches = new IdentityHashMap<>();
        ResolvableType type = ResolvableType.forClassWithGenerics(LoadingCache.class, String.class, Bucket.class);
        for (String name : context.getBeanNamesForType(type)) {
            caches.put(context.getBean(name), name);
        }
        ReflectionUtils.doWithFields(AuthRateLimitFilter.class, field -> {
            ReflectionUtils.makeAccessible(field);
            if (field.get(filter) instanceof LoadingCache<?, ?> cache) {
                caches.putIfAbsent(cache, field.getName());
            }
        }, field -> !Modifier.isStatic(field.getModifiers()));

        long sum = 0;
        for (Map.Entry<Object, String> entry : caches.entrySet()) {
            long cap = ((LoadingCache<?, ?>) entry.getKey()).policy().eviction()
                    .orElseThrow(() -> new AssertionError(entry.getValue() + " has no size cap"))
                    .getMaximum();
            sum += cap;
            if (TELEGRAM_CACHES.contains(entry.getValue())) {
                assertThat(cap).as(entry.getValue()).isEqualTo(TELEGRAM_CAP);
            } else {
                assertThat(cap).as(entry.getValue()).isLessThanOrEqualTo(DEFAULT_CAP);
            }
        }
        assertThat(caches).hasSizeGreaterThanOrEqualTo(MIN_CACHES);
        assertThat(caches.values()).containsAll(TELEGRAM_CACHES);
        assertThat(sum).isLessThanOrEqualTo(MAX_SUM);
    }
}
