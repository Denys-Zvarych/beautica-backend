package com.beautica.auth.appcheck;

import com.beautica.auth.social.support.JwksWireMockSupport;
import com.beautica.config.appcheck.AppCheckProperties;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** B671 (R-BS12) — extracting {@code JwksKeyCache} must not make App Check honour {@code Cache-Control}. */
@DisplayName("AppCheckJwks — fixed 6 h TTL regardless of the response's Cache-Control (B671)")
class AppCheckJwksTtlIndependenceTest {

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2026-12-19T12:00:00Z"));
    private final JwksWireMockSupport server = new JwksWireMockSupport();

    @AfterEach
    void stopServer() {
        server.stop();
    }

    private AppCheckJwks jwks(Integer maxAgeSeconds) {
        server.serve(JwksWireMockSupport.PATH, AppCheckTestTokens.jwksJson(), maxAgeSeconds);
        AppCheckProperties properties = new AppCheckProperties();
        properties.setJwksUrl(server.url());
        return new AppCheckJwks(RestClient.builder(), properties, clock);
    }

    @Test
    @DisplayName("max-age=60 does not shorten the 6 h TTL")
    void should_notRefresh_when_cacheControlShorterThanTtl() {
        AppCheckJwks jwks = jwks(60);
        jwks.keyFor(AppCheckTestTokens.KID);

        clock.advance(Duration.ofHours(5));
        jwks.keyFor(AppCheckTestTokens.KID);

        assertThat(server.requestCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("max-age of 24 h does not lengthen the 6 h TTL")
    void should_refreshAfterSixHours_when_cacheControlLonger() {
        AppCheckJwks jwks = jwks(86_400);
        jwks.keyFor(AppCheckTestTokens.KID);

        clock.advance(Duration.ofHours(6).plusSeconds(1));
        jwks.keyFor(AppCheckTestTokens.KID);

        assertThat(server.requestCount()).isEqualTo(2);
    }
}
