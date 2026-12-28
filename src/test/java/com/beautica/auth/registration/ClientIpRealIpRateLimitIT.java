package com.beautica.auth.registration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AUTH-D21 (phase 525) — the per-IP key end to end over HTTP, shaped as measured on staging: {@code X-Real-IP} is the
 * client and {@code X-Forwarded-For} is {@code "client, hop"}. Runs on the registration OTP send and forgot-password
 * at their real per-IP capacity (3). Every test owns its client addresses (TEST-NET / 2001:db8::/32).
 */
@TestPropertySource(properties = {
        "app.rate-limit.otp-send-capacity=3",
        "app.rate-limit.forgot-password-capacity=3"
})
@DisplayName("ClientIpRealIpRateLimitIT — per-IP key = X-Real-IP, IPv6 per /64 (AUTH-D21)")
class ClientIpRealIpRateLimitIT extends AbstractPhoneIdentityIT {

    private static final int CAPACITY = 3;
    private static final String FORGOT_URL = "/api/v1/auth/forgot-password";
    private static final String SHARED = "0.0.0.0";
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired
    @Qualifier("otpSendBuckets")
    private LoadingCache<String, Bucket> otpSendBuckets;

    /** The 0.0.0.0 bucket is shared by the whole Spring context. */
    @BeforeEach
    void clearSharedBucket() {
        otpSendBuckets.invalidate(SHARED);
    }

    private static String nextClient() {
        return "198.51.100." + (SEQUENCE.incrementAndGet() % 254 + 1);
    }

    private static String nextHop() {
        return "152.233.23." + (SEQUENCE.incrementAndGet() % 254 + 1);
    }

    private static String nextIpv6Prefix() {
        int n = 0x7000 + SEQUENCE.incrementAndGet();
        return "2001:db8:" + Integer.toHexString(n) + ":1";
    }

    private ResponseEntity<String> send(String url, Map<String, String> body, HttpHeaders headers) {
        headers.setContentType(MediaType.APPLICATION_JSON);
        try {
            return restTemplate.exchange(url, HttpMethod.POST,
                    new HttpEntity<>(objectMapper.writeValueAsString(body), headers), String.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private HttpStatus codeFor(String client, String hop) {
        return (HttpStatus) postBehindHop(client, hop, SEND_URL, Map.of("phone", newPhone())).getStatusCode();
    }

    private HttpStatus codeViaWorker(String address) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Real-IP", address);
        headers.set("CF-Connecting-IP", address);
        return (HttpStatus) send(SEND_URL, Map.of("phone", newPhone()), headers).getStatusCode();
    }

    private HttpStatus forgot(String client) {
        return (HttpStatus) postBehindHop(client, nextHop(), FORGOT_URL, Map.of("identifier", newPhone()))
                .getStatusCode();
    }

    @Test
    @DisplayName("one client over six changing hops → the 4th code request is 429")
    void should_return429_when_oneClientOverChangingHops() {
        String client = nextClient();

        for (int i = 1; i <= 6; i++) {
            assertThat(codeFor(client, nextHop())).as("send %d", i)
                    .isEqualTo(i <= CAPACITY ? HttpStatus.OK : HttpStatus.TOO_MANY_REQUESTS);
        }
    }

    @Test
    @DisplayName("two clients behind the same hop do not touch each other")
    void should_keepSeparateBudgets_when_twoClientsShareOneHop() {
        String hop = nextHop();
        String first = nextClient();
        String second = nextClient();
        for (int i = 0; i < CAPACITY; i++) {
            assertThat(codeFor(first, hop)).isEqualTo(HttpStatus.OK);
        }

        for (int i = 0; i < CAPACITY; i++) {
            assertThat(codeFor(second, hop)).as("second client, send %d", i + 1).isEqualTo(HttpStatus.OK);
        }
        assertThat(codeFor(first, hop)).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("a new CF-Connecting-IP and X-Real-IP on each request → 429; a normal client is still served")
    void should_shareOneBucket_when_requestsCarryCfConnectingIp() {
        for (int i = 0; i < CAPACITY; i++) {
            assertThat(codeViaWorker(nextClient())).isEqualTo(HttpStatus.OK);
        }

        assertThat(codeViaWorker(nextClient())).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(codeFor(nextClient(), nextHop())).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("one IPv6 /64 is one client on code sending; another /64 is not")
    void should_shareOtpSendBucket_when_twoAddressesInOneSlash64() {
        String prefix = nextIpv6Prefix();
        for (int i = 0; i < CAPACITY; i++) {
            assertThat(codeFor(prefix + ":0:0:0:1", nextHop())).isEqualTo(HttpStatus.OK);
        }

        assertThat(codeFor(prefix + ":a1b2:c3d4:e5f6:7788", nextHop())).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(codeFor(nextIpv6Prefix() + "::1", nextHop())).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("one IPv6 /64 is one client on forgot-password; another /64 is not")
    void should_shareForgotPasswordBucket_when_twoAddressesInOneSlash64() {
        String prefix = nextIpv6Prefix();
        for (int i = 1; i <= CAPACITY; i++) {
            assertThat(forgot(prefix + ":0:0:0:" + i)).isEqualTo(HttpStatus.OK);
        }

        assertThat(forgot(prefix + ":a1b2:c3d4:e5f6:7788")).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(forgot(nextIpv6Prefix() + "::1")).isEqualTo(HttpStatus.OK);
    }
}
