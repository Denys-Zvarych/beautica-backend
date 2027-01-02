package com.beautica.auth.appcheck;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.appcheck.AppCheckProperties;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;

import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@DisplayName("AppCheckJwks — key-set cache, stale-while-refresh and fetch throttling (B514, AUTH-54)")
class AppCheckJwksTest {

    private static final Instant T0 = Instant.parse("2026-11-17T10:00:00Z");
    private static final Duration NO_WAIT = Duration.ofSeconds(5);

    private final MutableTestClock clock = new MutableTestClock(T0);
    private final AppCheckProperties properties = new AppCheckProperties();
    private final PublicKey key = AppCheckTestTokens.publicKey();

    private AppCheckJwks jwks(Supplier<Map<String, PublicKey>> source) {
        return new AppCheckJwks(source, properties, clock);
    }

    @Test
    @DisplayName("an expired key set is still served to other callers while one caller's slow refresh is in flight")
    void should_serveStaleKeys_when_anotherCallerHoldsSlowRefresh() throws Exception {
        CountDownLatch fetchStarted = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);
        AtomicInteger fetches = new AtomicInteger();
        AppCheckJwks jwks = jwks(() -> {
            if (fetches.incrementAndGet() > 1) {
                fetchStarted.countDown();
                await(releaseFetch);
            }
            return Map.of(AppCheckTestTokens.KID, key);
        });
        jwks.keyFor(AppCheckTestTokens.KID);
        clock.advance(properties.getJwksCacheTtl().plusSeconds(1));
        CompletableFuture<Optional<PublicKey>> refresher =
                CompletableFuture.supplyAsync(() -> jwks.keyFor(AppCheckTestTokens.KID));
        assertThat(fetchStarted.await(5, TimeUnit.SECONDS)).as("refresh fetch started").isTrue();

        Optional<PublicKey> concurrent = assertTimeoutPreemptively(NO_WAIT,
                () -> jwks.keyFor(AppCheckTestTokens.KID), "a concurrent caller must not queue behind the refresh");

        releaseFetch.countDown();
        assertThat(concurrent).contains(key);
        assertThat(refresher.get(5, TimeUnit.SECONDS)).contains(key);
        assertThat(fetches.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("concurrent first callers wait for the one fetch instead of each fetching")
    void should_fetchOnce_when_cacheEmptyAndCallersConcurrent() throws Exception {
        CountDownLatch fetchStarted = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);
        AtomicInteger fetches = new AtomicInteger();
        AppCheckJwks jwks = jwks(() -> {
            fetches.incrementAndGet();
            fetchStarted.countDown();
            await(releaseFetch);
            return Map.of(AppCheckTestTokens.KID, key);
        });
        CompletableFuture<Optional<PublicKey>> first =
                CompletableFuture.supplyAsync(() -> jwks.keyFor(AppCheckTestTokens.KID));
        assertThat(fetchStarted.await(5, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<Optional<PublicKey>> second =
                CompletableFuture.supplyAsync(() -> jwks.keyFor(AppCheckTestTokens.KID));

        releaseFetch.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS)).contains(key);
        assertThat(second.get(5, TimeUnit.SECONDS)).contains(key);
        assertThat(fetches.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("a failed refresh after expiry keeps serving the last good key set")
    void should_serveStaleKeys_when_refreshFailsAfterExpiry() {
        AtomicInteger fetches = new AtomicInteger();
        AppCheckJwks jwks = jwks(() -> {
            if (fetches.incrementAndGet() > 1) {
                throw new IllegalStateException("jwks down");
            }
            return Map.of(AppCheckTestTokens.KID, key);
        });
        jwks.keyFor(AppCheckTestTokens.KID);
        clock.advance(properties.getJwksCacheTtl().plusSeconds(1));

        Optional<PublicKey> result = jwks.keyFor(AppCheckTestTokens.KID);

        assertThat(result).contains(key);
        assertThat(fetches.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("with nothing cached and the fetch failing, keys are reported unavailable")
    void should_throwUnavailable_when_firstFetchFails() {
        AppCheckJwks jwks = jwks(() -> {
            throw new IllegalStateException("jwks down");
        });

        assertThatThrownBy(() -> jwks.keyFor(AppCheckTestTokens.KID))
                .isInstanceOf(AppCheckKeysUnavailableException.class);
    }

    @Test
    @DisplayName("forged kids trigger at most one refetch per minimum interval")
    void should_refetchAtMostOncePerInterval_when_unknownKidsRepeat() {
        AtomicInteger fetches = new AtomicInteger();
        AppCheckJwks jwks = jwks(() -> {
            fetches.incrementAndGet();
            return Map.of(AppCheckTestTokens.KID, key);
        });
        jwks.keyFor(AppCheckTestTokens.KID);
        clock.advance(properties.getJwksMinRefetchInterval());

        Optional<PublicKey> first = jwks.keyFor("forged-1");
        Optional<PublicKey> second = jwks.keyFor("forged-2");

        assertThat(first).isEmpty();
        assertThat(second).isEmpty();
        assertThat(fetches.get()).isEqualTo(2);
    }

    @ParameterizedTest(name = "HTTP {0} {1}")
    @CsvSource({"403, application/json", "200, text/html"})
    @DisplayName("786 D10: a failed key load is one ERROR with service app-check and a reason, keys stay unavailable")
    void should_logOneErrorWithReason_when_keyLoadFails(int status, String contentType) {
        WireMockServer server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        server.start();
        server.stubFor(get(urlEqualTo("/v1/jwks")).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", contentType).withBody("<html><body>nope</body></html>")));
        properties.setJwksUrl("http://localhost:" + server.port() + "/v1/jwks");
        Logger logger = (Logger) LoggerFactory.getLogger(AppCheckJwks.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            AppCheckJwks jwks = new AppCheckJwks(RestClient.builder(), properties, clock);

            assertThatThrownBy(() -> jwks.keyFor(AppCheckTestTokens.KID))
                    .isInstanceOf(AppCheckKeysUnavailableException.class);

            assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.ERROR).singleElement().satisfies(e -> {
                assertThat(e.getMDCPropertyMap())
                        .containsEntry(ExternalCallFailure.TAG_SERVICE, "app-check")
                        .containsKey(ExternalCallFailure.TAG_REASON);
                assertThat(e.getMDCPropertyMap().get(ExternalCallFailure.TAG_REASON)).isNotBlank()
                        .isNotEqualTo(ExternalCallFailure.NONE);
                assertThat(e.getFormattedMessage()).contains("service=app-check op=jwks");
            });
        } finally {
            logger.detachAppender(logs);
            server.stop();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test latch never released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
