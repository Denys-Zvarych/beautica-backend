package com.beautica.common.security.jwks;

import com.beautica.auth.social.support.JwksWireMockSupport;
import com.beautica.auth.social.support.OidcTokenFixture;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("JwksKeyCache — TTL clamp, single-flight, refetch throttle, stale-on-error, body cap (B671, D10)")
class JwksKeyCacheTest {

    private static final Instant T0 = Instant.parse("2026-12-19T12:00:00Z");
    private static final String KID = OidcTokenFixture.KID;

    private final MutableTestClock clock = new MutableTestClock(T0);
    private final JwksWireMockSupport jwks = new JwksWireMockSupport();

    @AfterEach
    void stopServer() {
        jwks.stop();
    }

    private JwksKeyCache cache(String path) {
        JwksKeyCache.KeySource source = JwksHttpSource.create(RestClient.builder(), jwks.url(path), "test",
                Duration.ofSeconds(2), Duration.ofSeconds(5));
        return new JwksKeyCache("test", source, JwksKeyCache.Options.cacheControl(), clock);
    }

    private JwksKeyCache cache() {
        return cache(JwksWireMockSupport.PATH);
    }

    @Test
    @DisplayName("a tiny max-age is raised to 10 minutes")
    void should_clampMaxAgeLow() {
        jwks.serve(JwksWireMockSupport.PATH, OidcTokenFixture.jwksJson(), 1);
        JwksKeyCache cache = cache();
        cache.keyFor(KID);

        clock.advance(Duration.ofMinutes(9));
        cache.keyFor(KID);
        assertThat(jwks.requestCount()).as("still cached at 9 min").isEqualTo(1);

        clock.advance(Duration.ofMinutes(1).plusSeconds(1));
        cache.keyFor(KID);
        assertThat(jwks.requestCount()).as("refreshed after 10 min").isEqualTo(2);
    }

    @Test
    @DisplayName("a huge max-age is capped at 24 hours")
    void should_clampMaxAgeHigh() {
        jwks.serve(JwksWireMockSupport.PATH, OidcTokenFixture.jwksJson(), 999_999_999);
        JwksKeyCache cache = cache();
        cache.keyFor(KID);

        clock.advance(Duration.ofHours(23));
        cache.keyFor(KID);
        assertThat(jwks.requestCount()).isEqualTo(1);

        clock.advance(Duration.ofHours(1).plusSeconds(1));
        cache.keyFor(KID);
        assertThat(jwks.requestCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("a response without Cache-Control uses the 1 h default")
    void should_useDefaultTtl_when_noCacheControl() {
        jwks.serve(OidcTokenFixture.jwksJson());
        JwksKeyCache cache = cache();
        cache.keyFor(KID);

        clock.advance(Duration.ofMinutes(59));
        cache.keyFor(KID);
        clock.advance(Duration.ofMinutes(2));
        cache.keyFor(KID);

        assertThat(jwks.requestCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("8 parallel cold callers cause exactly one HTTP fetch")
    void should_fetchOnce_when_eightColdCallersRace() {
        jwks.serveSlowly(OidcTokenFixture.jwksJson(), 400);
        JwksKeyCache cache = cache();

        // Own pool: the callers block on the cache lock, and blocked common-pool workers would starve the JDK
        // HttpClient's own common-pool continuations (a test-harness artefact, not a cache behaviour).
        try (ExecutorService callers = Executors.newFixedThreadPool(8)) {
            List<CompletableFuture<Optional<PublicKey>>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                calls.add(CompletableFuture.supplyAsync(() -> cache.keyFor(KID), callers));
            }
            calls.forEach(c -> assertThat(c.orTimeout(10, TimeUnit.SECONDS).join()).isPresent());
        }

        assertThat(jwks.requestCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("an unknown kid triggers at most one refetch per 60 s")
    void should_throttleUnknownKidRefetch() {
        jwks.serve(OidcTokenFixture.jwksJson());
        JwksKeyCache cache = cache();
        cache.keyFor(KID);

        assertThat(cache.keyFor("forged-1")).isEmpty();
        assertThat(cache.keyFor("forged-2")).isEmpty();
        assertThat(jwks.requestCount()).as("inside 60 s of the last fetch").isEqualTo(1);

        clock.advance(Duration.ofSeconds(61));
        assertThat(cache.keyFor("forged-3")).isEmpty();
        assertThat(cache.keyFor("forged-4")).isEmpty();
        assertThat(jwks.requestCount()).as("one refetch after 61 s").isEqualTo(2);
    }

    @Test
    @DisplayName("a null kid never matches and never fetches beyond the cold fetch")
    void should_returnEmpty_when_kidNull() {
        jwks.serve(OidcTokenFixture.jwksJson());
        JwksKeyCache cache = cache();

        assertThat(cache.keyFor(null)).isEmpty();
        assertThat(jwks.requestCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("when a refresh fails, the last good keys keep being served")
    void should_serveStaleKeys_when_refreshFails() {
        jwks.serve(OidcTokenFixture.jwksJson());
        JwksKeyCache cache = cache();
        assertThat(cache.keyFor(KID)).isPresent();

        jwks.fail();
        clock.advance(Duration.ofHours(2));

        assertThat(cache.keyFor(KID)).isPresent();
        assertThat(jwks.requestCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("stale keys stop being served 7 days after expiry")
    void should_giveUp_when_staleWindowExceeded() {
        jwks.serve(OidcTokenFixture.jwksJson());
        JwksKeyCache cache = cache();
        cache.keyFor(KID);
        jwks.fail();

        clock.advance(Duration.ofHours(1).plus(Duration.ofDays(7)).plusMinutes(1));

        assertThatThrownBy(() -> cache.keyFor(KID)).isInstanceOf(JwksUnavailableException.class);
    }

    @Test
    @DisplayName("a cold cache with a failing fetch is JwksUnavailableException")
    void should_beUnavailable_when_coldAndFetchFails() {
        jwks.fail();

        assertThatThrownBy(() -> cache().keyFor(KID)).isInstanceOf(JwksUnavailableException.class);
    }

    @Test
    @DisplayName("a rotated key set is picked up on the next unknown kid after 60 s")
    void should_pickUpRotation() {
        jwks.serve(OidcTokenFixture.jwksJson("kid-a", OidcTokenFixture.key()));
        JwksKeyCache cache = cache();
        assertThat(cache.keyFor("kid-a")).isPresent();

        jwks.serve(OidcTokenFixture.jwksJson("kid-b", OidcTokenFixture.foreignKey()));
        clock.advance(Duration.ofSeconds(61));

        assertThat(cache.keyFor("kid-b")).isPresent();
    }

    @Test
    @DisplayName("a body trickled past the overall fetch deadline fails the fetch, and the lock is released")
    void should_failFetch_when_bodyTrickledPastDeadline() {
        jwks.serveDribbled(OidcTokenFixture.jwksJson(), 10, 6_000);
        JwksKeyCache.KeySource source = JwksHttpSource.create(RestClient.builder(), jwks.url(), "test",
                Duration.ofMillis(300), Duration.ofMillis(500));
        JwksKeyCache cache = new JwksKeyCache("test", source, JwksKeyCache.Options.cacheControl(), clock);
        long started = System.nanoTime();

        assertThatThrownBy(() -> cache.keyFor(KID)).isInstanceOf(JwksUnavailableException.class);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).as("gave up at the deadline, not after the 6 s body")
                .isLessThan(Duration.ofSeconds(4));
        jwks.serve(OidcTokenFixture.jwksJson());
        clock.advance(Duration.ofSeconds(61));
        assertThat(cache.keyFor(KID)).as("lock was released; the next fetch works").isPresent();
    }

    @Test
    @DisplayName("a caller blocked behind a stuck fetch gives up after the lock wait instead of waiting forever")
    void should_giveUp_when_lockHeldLongerThanLockWait() throws Exception {
        java.util.concurrent.CountDownLatch inFetch = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        JwksKeyCache cache = new JwksKeyCache("test", () -> {
            inFetch.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("stuck");
        }, JwksKeyCache.Options.cacheControl().withLockWait(Duration.ofMillis(300)), clock);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CompletableFuture<Optional<PublicKey>> holder = CompletableFuture.supplyAsync(() -> cache.keyFor(KID), pool);
            assertThat(inFetch.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> cache.keyFor(KID)).isInstanceOf(JwksUnavailableException.class);

            release.countDown();
            assertThatThrownBy(() -> holder.orTimeout(5, TimeUnit.SECONDS).join())
                    .hasCauseInstanceOf(JwksUnavailableException.class);
        }
    }

    @Test
    @DisplayName("a body over 64 KB is refused")
    void should_refuseOversizedBody() {
        jwks.serveBodyOfSize(JwksHttpSource.MAX_BODY_BYTES + 1);

        assertThatThrownBy(() -> cache().keyFor(KID)).isInstanceOf(JwksUnavailableException.class);
    }

    @Test
    @DisplayName("two URIs do not share entries")
    void should_keepSeparateCachesPerUri() {
        jwks.serve("/google", OidcTokenFixture.jwksJson("google-kid", OidcTokenFixture.key()), null);
        jwks.serve("/apple", OidcTokenFixture.jwksJson("apple-kid", OidcTokenFixture.foreignKey()), null);
        JwksKeyCache google = cache("/google");
        JwksKeyCache apple = cache("/apple");

        assertThat(google.keyFor("google-kid")).isPresent();
        assertThat(apple.keyFor("apple-kid")).isPresent();
        assertThat(google.keyFor("apple-kid")).isEmpty();
        assertThat(apple.keyFor("google-kid")).isEmpty();
    }

    @Test
    @DisplayName("Cache-Control max-age is parsed from a typical header, ignoring other directives")
    void should_parseMaxAge() {
        assertThat(JwksHttpSource.parseMaxAge("public, max-age=19728, must-revalidate"))
                .contains(Duration.ofSeconds(19728));
        assertThat(JwksHttpSource.parseMaxAge("no-store")).isEmpty();
        assertThat(JwksHttpSource.parseMaxAge(null)).isEmpty();
    }
}
