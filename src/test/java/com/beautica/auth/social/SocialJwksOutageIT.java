package com.beautica.auth.social;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Google JWKS outage — 503 + Retry-After, nothing consumed, recovers when keys return (B672, D17)")
class SocialJwksOutageIT extends AbstractSocialAuthIT {

    @Test
    @DisplayName("an unreachable JWKS with a stale cache is 503 + Retry-After 30 and writes nothing; the same token works once keys return")
    void should_return503AndWriteNothing_thenRecover() {
        clock.advance(Duration.ofDays(10)); // past the 7-day stale-on-error window of anything cached
        String token = googleToken().rs256();
        JWKS.fail();

        ResponseEntity<String> down = googleSignIn(token);

        assertThat(down.getStatusCode().value()).isEqualTo(503);
        assertThat(errorCode(json(down))).isEqualTo("SOCIAL_PROVIDER_UNAVAILABLE");
        assertThat(down.getHeaders().getFirst("Retry-After")).isEqualTo("30");
        assertThat(count("SELECT count(*) FROM auth_replay_guard")).isZero();
        assertThat(count("SELECT count(*) FROM social_signup_ticket")).isZero();

        JWKS.serve(com.beautica.auth.social.support.OidcTokenFixture.jwksJson());
        clock.advance(Duration.ofMinutes(2));
        ResponseEntity<String> recovered = googleSignIn(googleToken().rs256());

        assertThat200(recovered);
    }
}
