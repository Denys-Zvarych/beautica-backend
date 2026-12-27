package com.beautica.auth.social;

import com.beautica.support.ClientIpHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B673 (D8, S1, S5) — the identity link / unlink POSTs are limited 10 per 15 min per (account, network) in
 * {@code BookingRateLimitFilter} only; there is no pre-JWT per-IP bucket.
 */
@DisplayName("/users/me/identities POSTs — per (account, network) rate limit (B673, D8, S1, S5)")
class IdentityRateLimitIT extends AbstractIdentityIT {

    private static final int CAP = 10;
    private static final int UNAUTHENTICATED_FLOOD = 20;

    private ResponseEntity<String> unlinkFrom(String ip, String token) {
        HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ClientIpHeaders.set(headers, ip);
        return restTemplate.postForEntity(IDENTITIES_URL + "/GOOGLE/unlink",
                new HttpEntity<>("{\"currentPassword\":\"x\"}", headers), String.class);
    }

    private String freshIp() {
        int n = Math.abs(UUID.randomUUID().hashCode());
        return "172.31." + (n / 250 % 250) + "." + (n % 250 + 1);
    }

    @Test
    @DisplayName("the 11th call from one network for one account is 429")
    void should_return429_when_eleventhCallFromOneNetwork() {
        Account account = passwordAccount("CLIENT");
        String ip = freshIp();

        for (int i = 0; i < CAP; i++) {
            assertThat(unlinkFrom(ip, account.accessToken()).getStatusCode().value()).isEqualTo(404);
        }

        assertThat(unlinkFrom(ip, account.accessToken()).getStatusCode().value()).isEqualTo(429);
    }

    @Test
    @DisplayName("S1: the same account from a second network is not limited by the first network's calls")
    void should_notLimitSecondNetwork_when_firstNetworkExhausted() {
        Account account = passwordAccount("CLIENT");
        String ipA = freshIp();
        String ipB = freshIp();
        for (int i = 0; i <= CAP; i++) {
            unlinkFrom(ipA, account.accessToken());
        }

        ResponseEntity<String> fromB = unlinkFrom(ipB, account.accessToken());

        assertThat(unlinkFrom(ipA, account.accessToken()).getStatusCode().value()).as("network A stays limited")
                .isEqualTo(429);
        assertThat(fromB.getStatusCode().value()).as("network B has its own budget").isEqualTo(404);
    }

    @Test
    @DisplayName("S5: 20 unauthenticated POSTs from a network never 429 a later signed-in call from that network")
    void should_notLimitSignedInCall_when_unauthenticatedFlood() {
        Account account = passwordAccount("CLIENT");
        String ip = freshIp();

        for (int i = 0; i < UNAUTHENTICATED_FLOOD; i++) {
            assertThat(unlinkFrom(ip, null).getStatusCode().value()).isEqualTo(401);
        }

        assertThat(unlinkFrom(ip, account.accessToken()).getStatusCode().value()).isEqualTo(404);
    }
}
