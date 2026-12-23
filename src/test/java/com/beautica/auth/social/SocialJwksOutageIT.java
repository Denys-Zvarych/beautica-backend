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

    // ── B687 (B-Q4, AUTH-120): every Apple / Google entry is 503 + Retry-After and consumes nothing ───────────────

    private void outage() {
        clock.advance(Duration.ofDays(10));
        JWKS.fail();
    }

    private void assertUnavailable(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst("Retry-After")).isNotBlank();
    }

    @Test
    void should_return503ForLinkAndStepUp_when_googleKeysUnavailable() {
        String email = "jw-" + java.util.UUID.randomUUID() + "@example.com";
        java.util.UUID id = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        linkIdentity(id, "g-x", "a@example.com");
        java.util.UUID other = seedAccount("CLIENT", "o-" + java.util.UUID.randomUUID() + "@example.com", true,
                null, FIXTURE_PASSWORD);
        outage(); // first: access tokens are stamped with the same clock and would expire across the advance
        String access = accessToken(jdbcTemplate.queryForObject("SELECT email FROM users WHERE id = ?",
                String.class, other));
        String noPassword = accessToken(email);
        String linkToken = googleToken().rs256();

        assertUnavailable(postAs(access, "/api/v1/users/me/identities/google",
                java.util.Map.of("idToken", linkToken, "currentPassword", FIXTURE_PASSWORD)));
        jdbcTemplate.update("UPDATE users SET password_hash = NULL WHERE id = ?", id);
        assertUnavailable(postAs(noPassword, "/api/v1/users/me/identities/GOOGLE/unlink",
                java.util.Map.of("reauthToken", java.util.Map.of("provider", "GOOGLE", "token", linkToken))));
        assertThat(count("SELECT count(*) FROM auth_replay_guard")).isZero();
        assertThat(count("SELECT count(*) FROM user_identity")).isOne();
    }
}
