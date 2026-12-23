package com.beautica.auth.social;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One extra context for the whole class: the register and login buckets are 3 instead of the test profile's 100000, so
 * the shared-bucket cases (D9) can exhaust them in a few calls. Every test uses its own client IP.
 */
@TestPropertySource(properties = {"app.rate-limit.register-capacity=3", "app.rate-limit.login-capacity=3"})
@DisplayName("Social endpoints — per-IP rate limits: google 20 / 15 min, register + link-login share the register / login buckets (B672, D9)")
class SocialRateLimitIT extends AbstractSocialAuthIT {

    @Test
    @DisplayName("the 21st request from one IP is 429 with Retry-After 900; another IP is unaffected")
    void should_return429_afterTwentyRequestsFromOneIp() {
        ResponseEntity<String> last = null;
        for (int i = 0; i < 20; i++) {
            last = googleSignIn("garbage-" + i);
            assertThat(last.getStatusCode().value()).isEqualTo(401);
        }

        ResponseEntity<String> limited = googleSignIn("garbage-21");
        ResponseEntity<String> otherIp = postFrom("10.250.250.250", GOOGLE_URL, java.util.Map.of("idToken", "x"));

        assertThat(limited.getStatusCode().value()).isEqualTo(429);
        assertThat(limited.getHeaders().getFirst("Retry-After")).isEqualTo("900");
        assertThat(otherIp.getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("two IPv6 addresses of one /64 share the bucket; another /64 does not")
    void should_shareBucket_acrossOneIpv6Prefix() {
        for (int i = 0; i < 20; i++) {
            postFrom("2001:db8:1:2::" + Integer.toHexString(i + 1), GOOGLE_URL, java.util.Map.of("idToken", "g" + i));
        }

        ResponseEntity<String> samePrefix = postFrom("2001:db8:1:2:ffff::9", GOOGLE_URL, java.util.Map.of("idToken", "x"));
        ResponseEntity<String> sameAs = postFrom("2001:db8:1:2::ffff", GOOGLE_URL, java.util.Map.of("idToken", "x"));
        ResponseEntity<String> otherPrefix = postFrom("2001:db8:1:3::1", GOOGLE_URL, java.util.Map.of("idToken", "x"));

        assertThat(sameAs.getStatusCode().value()).isEqualTo(429);
        assertThat(otherPrefix.getStatusCode().value()).isEqualTo(401);
        assertThat(samePrefix.getStatusCode().value()).isEqualTo(429); // low 64 bits differ, same /64
    }

    @Test
    @DisplayName("/auth/social/register shares the /auth/register bucket: 3 register calls exhaust it, then social register is 429 with Retry-After")
    void should_limitSocialRegister_when_registerBucketExhausted() {
        for (int i = 0; i < 3; i++) {
            assertThat(post("/api/v1/auth/register", Map.of("x", "y")).getStatusCode().value()).isNotEqualTo(429);
        }

        ResponseEntity<String> limited = post(REGISTER_URL, Map.of("socialTicket", "t", "registrationTicket", "r"));

        assertThat(limited.getStatusCode().value()).isEqualTo(429);
        assertThat(limited.getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(postFrom("10.251.251.251", REGISTER_URL, Map.of("x", "y")).getStatusCode().value())
                .as("another IP keeps its own bucket").isNotEqualTo(429);
    }

    @Test
    @DisplayName("/auth/social/link-login shares the /auth/login bucket: 3 login calls exhaust it, then link-login is 429 with Retry-After")
    void should_limitLinkLogin_when_loginBucketExhausted() {
        for (int i = 0; i < 3; i++) {
            assertThat(post(LOGIN_URL, Map.of("identifier", "nobody@example.com", "password", FIXTURE_PASSWORD))
                    .getStatusCode().value()).isEqualTo(401);
        }

        ResponseEntity<String> limited = post(LINK_LOGIN_URL, Map.of("socialTicket", "t",
                "identifier", "nobody@example.com", "password", FIXTURE_PASSWORD));

        assertThat(limited.getStatusCode().value()).isEqualTo(429);
        assertThat(limited.getHeaders().getFirst("Retry-After")).isNotBlank();
    }

    @Test
    @DisplayName("the other direction: 3 link-login calls exhaust the login bucket, then /auth/login is 429")
    void should_limitLogin_when_linkLoginExhaustedTheSharedBucket() {
        for (int i = 0; i < 3; i++) {
            post(LINK_LOGIN_URL, Map.of("socialTicket", "t" + i, "identifier", "nobody@example.com",
                    "password", FIXTURE_PASSWORD));
        }

        ResponseEntity<String> limited = post(LOGIN_URL, Map.of("identifier", "nobody@example.com",
                "password", FIXTURE_PASSWORD));

        assertThat(limited.getStatusCode().value()).isEqualTo(429);
    }

    @Test
    @DisplayName("a rate-limited sign-in writes no replay row and does not use up the token: it is accepted from another IP")
    void should_writeNoReplayRow_when_requestRateLimited() {
        String sub = "g-" + UUID.randomUUID();
        linkIdentity(seedAccount("CLIENT", null, false, newPhone(), null), sub, "a@example.com");
        String token = googleToken(sub).rs256();
        for (int i = 0; i < 20; i++) {
            googleSignIn("garbage-" + i);
        }
        int rowsBefore = count("SELECT count(*) FROM auth_replay_guard");

        ResponseEntity<String> limited = googleSignIn(token);

        assertThat(limited.getStatusCode().value()).isEqualTo(429);
        assertThat(count("SELECT count(*) FROM auth_replay_guard")).isEqualTo(rowsBefore);
        assertThat200(postFrom("10.252.252.252", GOOGLE_URL, Map.of("idToken", token)));
    }

    @Test
    @DisplayName("the 21st /auth/social/apple/nonce in 15 minutes is 429 with Retry-After (B687, B-Q3)")
    void should_return429_when_21AppleNonceRequests() {
        for (int i = 0; i < 20; i++) {
            assertThat(post("/api/v1/auth/social/apple/nonce", Map.of()).getStatusCode().value()).isNotEqualTo(429);
        }

        ResponseEntity<String> limited = post("/api/v1/auth/social/apple/nonce", Map.of());

        assertThat(limited.getStatusCode().value()).isEqualTo(429);
        assertThat(limited.getHeaders().getFirst("Retry-After")).isNotBlank();
    }

    @Test
    @DisplayName("Google and Apple sign-in share one bucket: 11 + 10 gives 429 on the 21st (B687, B-Q14)")
    void should_shareSignInBucket_betweenGoogleAndApple() {
        for (int i = 0; i < 11; i++) {
            googleSignIn("garbage-" + i);
        }
        ResponseEntity<String> last = null;
        for (int i = 0; i < 10; i++) {
            last = post("/api/v1/auth/social/apple", Map.of("identityToken", "garbage-" + i));
        }

        assertThat(last.getStatusCode().value()).isEqualTo(429);
    }
}
