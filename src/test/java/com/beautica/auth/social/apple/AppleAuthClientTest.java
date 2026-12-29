package com.beautica.auth.social.apple;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.SocialAuthProperties;
import tools.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

@DisplayName("AppleAuthClient — timeouts, overall deadline and body cap (B687, D7)")
class AppleAuthClientTest {

    private static final String PATH = "/auth/token";

    private final WireMockServer server = new WireMockServer(options().dynamicPort());
    private AppleAuthClient client;
    private AppleClientSecretFactory secrets;
    private SocialAuthProperties properties;

    @BeforeEach
    void start() {
        server.start();
        secrets = mock(AppleClientSecretFactory.class);
        when(secrets.create(anyString())).thenReturn("secret");
        properties = mock(SocialAuthProperties.class);
        when(properties.apple()).thenReturn(new SocialAuthProperties.Apple(false, List.of(), "", "", "",
                SocialAuthProperties.APPLE_JWKS_URL, server.baseUrl() + PATH, server.baseUrl() + "/revoke"));
        client = new AppleAuthClient(RestClient.builder(), properties, secrets, tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build());
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private static String body(int size) {
        String head = "{\"id_token\":\"a.b.c\",\"refresh_token\":\"r\",\"pad\":\"";
        return head + "x".repeat(size - head.length() - 2) + "\"}";
    }

    private void serve(String body) {
        server.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    private void assertFails(String reason) {
        assertThatThrownBy(() -> client.exchangeCode("client", "code"))
                .isInstanceOf(AppleCallException.class)
                .extracting(e -> ((AppleCallException) e).reason()).isEqualTo(reason);
    }

    @Test
    void should_fail_when_headersDelayedBeyondReadTimeout() {
        server.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(200).withFixedDelay(6_000)));
        Instant start = Instant.now();

        assertThatThrownBy(() -> client.exchangeCode("client", "code")).isInstanceOf(AppleCallException.class);

        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(6));
    }

    @Test
    @DisplayName("revoke: an answer slower than the 5 s read timeout is «timeout» with no status")
    void should_failWithTimeout_when_revokeExceedsReadTimeout() {
        server.stubFor(post(urlEqualTo("/revoke")).willReturn(aResponse().withStatus(200).withFixedDelay(8_000)));
        Instant start = Instant.now();

        assertThatThrownBy(() -> client.revoke("client", "refresh"))
                .isInstanceOfSatisfying(AppleCallException.class, e -> {
                    assertThat(e.reason()).isEqualTo(ExternalCallFailure.TIMEOUT);
                    assertThat(e.http()).isNull();
                });

        assertThat(Duration.between(start, Instant.now())).as("the read timeout, not the 8 s answer")
                .isBetween(Duration.ofMillis(4_500), Duration.ofMillis(7_500));
    }

    @Test
    void should_fail_when_bodyDripsSlowly() {
        server.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(body(100))
                .withChunkedDribbleDelay(15, 15_000)));
        Instant start = Instant.now();

        assertThatThrownBy(() -> client.exchangeCode("client", "code")).isInstanceOf(AppleCallException.class);

        assertThat(Duration.between(start, Instant.now())).as("bounded well below the 15 s drip")
                .isLessThan(Duration.ofSeconds(11));
    }

    @Test
    void should_accept_when_bodyIsExactly64KiB() {
        serve(body(AppleAuthClient.MAX_BODY_BYTES));

        assertThat(client.exchangeCode("client", "code").refreshToken()).isEqualTo("r");
    }

    @Test
    void should_fail_when_bodyIsOver64KiB() {
        serve(body(AppleAuthClient.MAX_BODY_BYTES + 1));

        assertFails(AppleAuthClient.BODY_TOO_LARGE);
    }

    @Test
    void should_fail_when_noRefreshToken() {
        serve("{\"id_token\":\"a.b.c\"}");

        assertFails(AppleAuthClient.NO_REFRESH_TOKEN);
    }

    /**
     * The read timeout already bounds headers AND body (Spring 6.2), so a slow server never reaches the 10 s deadline.
     * Time spent outside the JDK request (here: a stuck interceptor) is what only the overall deadline cuts.
     */
    @Test
    @DisplayName("a call stuck outside the read timeout is cut by the 10 s overall deadline and its thread interrupted")
    void should_failWithTimeout_when_callOutlivesOverallDeadline() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AppleAuthClient stuck = new AppleAuthClient(RestClient.builder().requestInterceptor((request, bytes, next) -> {
            try {
                never.await(25, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw new IOException("interrupted");
            }
            return next.execute(request, bytes);
        }), properties, secrets, tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build());
        serve("{\"id_token\":\"a.b.c\",\"refresh_token\":\"r\"}");
        Instant start = Instant.now();

        assertThatThrownBy(() -> stuck.exchangeCode("client", "code"))
                .isInstanceOf(AppleCallException.class)
                .extracting(e -> ((AppleCallException) e).reason()).isEqualTo(ExternalCallFailure.TIMEOUT);

        assertThat(Duration.between(start, Instant.now()))
                .isBetween(Duration.ofMillis(9_500), Duration.ofSeconds(14));
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).as("the calling thread was cancelled").isTrue();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"{\"id_token\":", "<html><body>Bad Gateway</body></html>"})
    @DisplayName("phase 710: a body that is not JSON is «unreadable_response»")
    void should_failAsUnreadable_when_tokenBodyIsNotJson(String body) {
        serve(body);

        assertFails(ExternalCallFailure.UNREADABLE_RESPONSE);
    }

    @Test
    @DisplayName("phase 710: an unknown field in the token answer is ignored")
    void should_returnTokens_when_answerHasUnknownField() {
        serve("{\"id_token\":\"a.b.c\",\"refresh_token\":\"r\",\"new_field\":{\"x\":1}}");

        assertThat(client.exchangeCode("client", "code").refreshToken()).isEqualTo("r");
    }
}
