package com.beautica.auth.appcheck;

import ch.qos.logback.classic.Logger;
import com.beautica.auth.registration.AbstractPhoneIdentityIT;
import com.beautica.common.exception.IdentityException;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.RefusalAlarm;
import com.beautica.common.observability.SentryEventCapture;
import com.beautica.common.observability.WatchState;
import com.beautica.config.ClientVersionProperties;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.config.appcheck.AppCheckProperties;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Phase 793 — App Check in ENFORCE blocks only after one good token, on real PostgreSQL. A "new context" is an
 * {@link ApplicationContextRunner} with the real proof, alarm and guard beans over the same table.
 */
@TestPropertySource(properties = {
        "app.auth.app-check.mode=ENFORCE",
        "app.auth.app-check.project-number=" + AppCheckTestTokens.PROJECT_NUMBER,
        "app.auth.app-check.app-ids=" + AppCheckTestTokens.APP_ID,
        "app.auth.app-check.jwks-min-refetch-interval=0s"})
@DisplayName("App Check ENFORCE blocks only once proven (phase 793)")
class AppCheckProofIT extends AbstractPhoneIdentityIT {

    private static final String JWKS_PATH = "/v1/jwks";
    private static final WireMockServer JWKS = startJwksStub();

    @Autowired
    @Qualifier("watchStateExecutor")
    private TaskExecutor watchStateExecutor;

    @Autowired
    private AppCheckVerifier verifier;

    @Autowired
    private ClientVersionProperties clientVersion;

    @Autowired
    private AppCheckProofs proofs;

    private static WireMockServer startJwksStub() {
        WireMockServer server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        server.start();
        server.stubFor(get(urlEqualTo(JWKS_PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(AppCheckTestTokens.jwksJson())));
        return server;
    }

    @DynamicPropertySource
    static void jwksUrl(DynamicPropertyRegistry registry) {
        registry.add("app.auth.app-check.jwks-url", () -> "http://localhost:" + JWKS.port() + JWKS_PATH);
    }

    @AfterEach
    void drainWatchState() {
        CompletableFuture.runAsync(() -> { }, watchStateExecutor).orTimeout(10, TimeUnit.SECONDS).join();
    }

    private static String goodToken() {
        return AppCheckTestTokens.token(Instant.now(), b -> b.id(UUID.randomUUID().toString()));
    }

    private static MockHttpServletRequest request(String token) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", SEND_URL);
        if (token != null) {
            request.addHeader(AppCheckGuard.HEADER, token);
        }
        return request;
    }

    /** A fresh application context over the same table. */
    private ApplicationContextRunner context(AppCheckMode mode, String... appIds) {
        AppCheckProperties properties = new AppCheckProperties();
        properties.setMode(mode);
        properties.setProjectNumber(AppCheckTestTokens.PROJECT_NUMBER);
        properties.setAppIds(appIds.length == 0 ? List.of(AppCheckTestTokens.APP_ID) : List.of(appIds));
        return new ApplicationContextRunner()
                .withBean(JdbcTemplate.class, () -> jdbcTemplate)
                .withBean("watchStateExecutor", SyncTaskExecutor.class,
                        (Supplier<SyncTaskExecutor>) SyncTaskExecutor::new)
                .withBean(AppCheckProperties.class, () -> properties)
                .withBean(Clock.class, Clock::systemUTC)
                .withBean(WatchState.class)
                .withBean(RefusalAlarm.class)
                .withBean(AppCheckVerifier.class, () -> verifier)
                .withBean(AppCheckReplayStore.class)
                .withBean(SimpleMeterRegistry.class)
                .withBean(ClientVersionProperties.class, () -> clientVersion)
                .withBean(AppCheckProofs.class)
                .withBean(AppCheckGuard.class);
    }

    private static void assertBlocked(AppCheckGuard guard) {
        assertThatThrownBy(() -> guard.check(request(null))).isInstanceOf(IdentityException.class);
    }

    @Test
    @DisplayName("empty table: no token passes and the SMS goes out; a good token; then no token is 403, also after "
            + "a restart")
    void should_blockAfterFirstGoodToken_when_tableEmpty() {
        String first = newPhone();
        assertThat(sendCode(first).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lastCodeSentTo(first)).matches("\\d{6}");
        HttpHeaders headers = new HttpHeaders();
        headers.set(AppCheckGuard.HEADER, goodToken());

        assertThat(post(SEND_URL, Map.of("phone", newPhone()), headers).getStatusCode()).isEqualTo(HttpStatus.OK);
        String after = newPhone();

        assertThat(sendCode(after).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(smsCountTo(after)).isZero();

        restart();
        String restarted = newPhone();

        assertThat(sendCode(restarted).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(smsCountTo(restarted)).isZero();
    }

    /** The running server loses its memory and reads again, as a new process does: only the row is left. */
    private void restart() {
        drainWatchState();
        AppCheckProofTestSupport.forget(proofs);
        assertThat(proofs.isProven()).as("memory is gone before the read").isFalse();
        proofs.readAtStart();
    }

    @Test
    @DisplayName("empty table: a new ENFORCE context lets the very first request through, before any job run")
    void should_passFirstRequest_when_newContextOverEmptyTable() {
        context(AppCheckMode.ENFORCE).run(c -> assertThatCode(
                () -> c.getBean(AppCheckGuard.class).check(request(null))).doesNotThrowAnyException());
    }

    @Test
    @DisplayName("proof collected in LOG_ONLY: a new ENFORCE context blocks from the first request, also with a new "
            + "app id and after LOG_ONLY again")
    void should_stayProven_when_contextsRestart() {
        context(AppCheckMode.LOG_ONLY).run(c -> c.getBean(AppCheckGuard.class).check(request(goodToken())));

        context(AppCheckMode.ENFORCE).run(c -> assertBlocked(c.getBean(AppCheckGuard.class)));
        context(AppCheckMode.LOG_ONLY).run(c -> assertThatCode(
                () -> c.getBean(AppCheckGuard.class).check(request(null))).doesNotThrowAnyException());
        context(AppCheckMode.ENFORCE).run(c -> assertBlocked(c.getBean(AppCheckGuard.class)));
        context(AppCheckMode.ENFORCE, AppCheckTestTokens.APP_ID, AppCheckTestTokens.OTHER_APP_ID)
                .run(c -> assertBlocked(c.getBean(AppCheckGuard.class)));
        context(AppCheckMode.ENFORCE, AppCheckTestTokens.OTHER_APP_ID)
                .run(c -> assertBlocked(c.getBean(AppCheckGuard.class)));
    }

    @EnableScheduling
    static class Scheduling {
    }

    @Test
    @DisplayName("one Sentry event for not_proven in the first minute after start")
    void should_raiseOneNotProvenEvent_when_started() {
        try (SentryEventCapture sentry =
                     SentryEventCapture.attach((Logger) LoggerFactory.getLogger(AppCheckProofs.class))) {
            context(AppCheckMode.ENFORCE).withUserConfiguration(Scheduling.class).run(c -> {
                await().atMost(Duration.ofSeconds(30)).until(() -> !sentry.forwarded().isEmpty());
                c.getBean(AppCheckProofs.class).tick();
            });

            assertThat(sentry.forwarded()).singleElement().satisfies(event -> assertThat(event.getTags())
                    .containsEntry(ExternalCallFailure.TAG_SERVICE, "app-check")
                    .containsEntry(ExternalCallFailure.TAG_REASON, "not_proven"));
        }
    }

    @Test
    @DisplayName("20 first tokens at once: one proof row, no error")
    void should_storeOneRow_when_twentyFirstTokensRace() {
        context(AppCheckMode.ENFORCE).run(c -> {
            AppCheckGuard guard = c.getBean(AppCheckGuard.class);
            atOnce(20, i -> {
                guard.check(request(goodToken()));
                return null;
            });
        });

        assertThat(jdbcTemplate.queryForMap("SELECT COUNT(*) AS rows, SUM(ok_count) AS oks FROM watch_state "
                + "WHERE name LIKE 'app-check-proof:%'"))
                .containsEntry("rows", 1L)
                .hasEntrySatisfying("oks", oks -> assertThat(oks.toString()).isEqualTo("20"));
    }

    @RepeatedTest(5)
    @DisplayName("20 claims at once from two instances: exactly one, with no row and with a row older than 6 h")
    void should_grantOneClaim_when_twentyRace() throws Exception {
        WatchState one = new WatchState(jdbcTemplate, new SyncTaskExecutor());
        WatchState two = new WatchState(jdbcTemplate, new SyncTaskExecutor());
        Instant now = Instant.parse("2027-01-02T10:00:00Z");
        Duration cooldown = Duration.ofHours(6);

        for (Instant at : List.of(now, now.plus(cooldown).plusSeconds(1))) {
            List<Boolean> granted = atOnce(20,
                    i -> (i % 2 == 0 ? one : two).claimAlert("app-check-alarm:not_proven", at, cooldown));
            assertThat(granted).filteredOn(Boolean::booleanValue).hasSize(1);
        }
    }

    private interface Call<T> {
        T run(int index);
    }

    private static <T> List<T> atOnce(int threads, Call<T> call) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.run(index);
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
