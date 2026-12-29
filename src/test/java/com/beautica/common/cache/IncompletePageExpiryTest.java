package com.beautica.common.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("IncompletePageExpiry — unit")
class IncompletePageExpiryTest {

    private static final Duration TTL = Duration.ofSeconds(60);
    private static final Duration ONE_SECOND = Duration.ofSeconds(1);
    private static final Duration TICK = Duration.ofNanos(1);
    private static final Pageable PAGEABLE = PageRequest.of(0, 20);
    private static final Page<String> COMPLETE = new PageImpl<>(List.of("a", "b"), PAGEABLE, 2);
    private static final Page<String> INCOMPLETE = new IncompletePage<>(List.of("a"), PAGEABLE, 1);
    private static final String KEY = "key";

    private final AtomicLong nanos = new AtomicLong();
    private final Cache<Object, Object> cache = Caffeine.newBuilder()
            .ticker(nanos::get)
            .expireAfter(new IncompletePageExpiry(TTL))
            .build();

    @Test
    @DisplayName("a complete page lives the normal time")
    void should_keepNormalLifetime_when_complete() {
        cache.put(KEY, COMPLETE);

        advance(TTL.minus(TICK));
        assertThat(cache.getIfPresent(KEY)).isSameAs(COMPLETE);
        advance(TICK);
        assertThat(cache.getIfPresent(KEY)).isNull();
    }

    @Test
    @DisplayName("an incomplete page lives one second")
    void should_liveOneSecond_when_incomplete() {
        cache.put(KEY, INCOMPLETE);

        advance(ONE_SECOND.minus(TICK));
        assertThat(cache.getIfPresent(KEY)).isSameAs(INCOMPLETE);
        advance(TICK);
        assertThat(cache.getIfPresent(KEY)).isNull();
    }

    @Test
    @DisplayName("a complete page replacing an incomplete one gets the full time")
    void should_getFullLifetime_when_incompleteIsReplacedByComplete() {
        cache.put(KEY, INCOMPLETE);
        advance(ONE_SECOND.minus(TICK));

        cache.put(KEY, COMPLETE);

        advance(TTL.minus(TICK));
        assertThat(cache.getIfPresent(KEY)).isSameAs(COMPLETE);
        advance(TICK);
        assertThat(cache.getIfPresent(KEY)).isNull();
    }

    @Test
    @DisplayName("an incomplete page replacing a complete one gets one second, not the rest of the old time")
    void should_getOneSecond_when_completeIsReplacedByIncomplete() {
        cache.put(KEY, COMPLETE);
        advance(ONE_SECOND);

        cache.put(KEY, INCOMPLETE);

        advance(ONE_SECOND);
        assertThat(cache.getIfPresent(KEY)).isNull();
    }

    @Test
    @DisplayName("a read neither extends nor shortens the lifetime")
    void should_keepExpiryTime_when_read() {
        cache.put(KEY, COMPLETE);
        advance(TTL.dividedBy(2));
        assertThat(cache.getIfPresent(KEY)).isSameAs(COMPLETE);

        advance(TTL.dividedBy(2).minus(TICK));
        assertThat(cache.getIfPresent(KEY)).isSameAs(COMPLETE);
        advance(TICK);
        assertThat(cache.getIfPresent(KEY)).isNull();
    }

    private void advance(Duration by) {
        nanos.addAndGet(by.toNanos());
    }
}
