package com.beautica.config;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.auth.TokensValidAfterCache;
import org.apache.coyote.ProtocolHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 753 — requests run on Tomcat's ordinary pool, so parallel requests of one user cannot pin every carrier. */
@DisplayName("RequestThreadsIT — request threads are not virtual; parallel requests of one user do not hang")
class RequestThreadsIT extends AbstractIntegrationTest {

    private static final int PARALLEL = 40;
    private static final int ROUNDS = 20;
    private static final Duration ROUND_LIMIT = Duration.ofSeconds(10);

    @LocalServerPort
    private int port;

    @Autowired
    private ServletWebServerApplicationContext serverContext;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private TokensValidAfterCache tokensValidAfterCache;

    @Test
    @DisplayName("work given to the running Tomcat executor is not on a virtual thread")
    void should_runOnPlatformThread_when_workGivenToTomcatExecutor() throws Exception {
        ProtocolHandler protocol = ((TomcatWebServer) serverContext.getWebServer())
                .getTomcat().getConnector().getProtocolHandler();
        var virtual = new FutureTask<>(() -> Thread.currentThread().isVirtual());

        protocol.getExecutor().execute(virtual);

        assertThat(virtual.get(5, TimeUnit.SECONDS)).isFalse();
    }

    @Test
    @DisplayName("40 parallel GET /users/me of one user right after invalidate, 20 rounds: each under 10 s, all 200")
    void should_answerEveryRequest_when_oneUserSendsParallelRequestsOnAColdCache() throws Exception {
        UUID userId = UUID.randomUUID();
        String email = "threads-" + userId + "@beautica.test";
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                + "VALUES (?, ?, 'x-not-used', 'CLIENT', true, true)", userId, email);
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/users/me"))
                .header("Authorization", "Bearer " + jwtTokenProvider.generateAccessToken(userId, email, Role.CLIENT))
                .timeout(ROUND_LIMIT)
                .build();

        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(ROUND_LIMIT).build()) {
            for (int round = 1; round <= ROUNDS; round++) {
                tokensValidAfterCache.invalidate(userId);
                List<CompletableFuture<HttpResponse<Void>>> responses = IntStream.range(0, PARALLEL)
                        .mapToObj(i -> client.sendAsync(request, HttpResponse.BodyHandlers.discarding()))
                        .toList();

                CompletableFuture.allOf(responses.toArray(CompletableFuture[]::new))
                        .get(ROUND_LIMIT.toSeconds(), TimeUnit.SECONDS);

                assertThat(responses).as("round %d", round)
                        .extracting(response -> response.join().statusCode())
                        .containsOnly(200);
            }
        }
    }
}
