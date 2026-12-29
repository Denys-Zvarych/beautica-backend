package com.beautica.media;

import com.beautica.config.TestSecurityConfig;
import com.beautica.media.service.R2StorageService;
import com.beautica.support.ClientIpHeaders;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bucket4j.TimeMeter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * Phase 618 (MED-52 / MED-53) — portfolio add/delete run on their own per-user bucket (45, greedy one per 20 s) plus
 * a per-IP backstop (120), off the 10/min media bucket. Real stack with the PRODUCTION values (the shared test profile
 * lifts every cap to 100000); the media bucket is pinned to its production 10 to prove it still bites elsewhere.
 * Every case sends its own {@code X-Real-IP} IP so no case spends another's 120 IP tokens. The portfolio
 * bucket caches run on a frozen {@link TimeMeter} (test-only bean; production uses the system clock), so continuous
 * refill can never turn an expected 429 into a 2xx on a slow runner.
 */
@Import(TestSecurityConfig.class)
@TestPropertySource(properties = {
        "app.rate-limit.portfolio-upload-user-capacity=45",
        "app.rate-limit.portfolio-upload-ip-capacity=120",
        "app.rate-limit.portfolio-upload-refill-minutes=15",
        "app.rate-limit.media-upload-capacity=10"
})
@DisplayName("Portfolio upload rate limit — per-user bucket, IP backstop, old media bucket intact (phase 618)")
class PortfolioUploadRateLimitIT extends AbstractMediaIntegrationTest {

    private static final String MASTER_PORTFOLIO_URL = "/api/v1/media/portfolio";
    private static final int PORTFOLIO_CAP = 30;
    private static final int USER_BURST = 45;
    private static final int MAX_RETRY_AFTER_SECONDS = 20;
    private static final int IP_BURST = 120;
    private static final int USERS_BEHIND_ONE_IP = 3;
    /** Per user: 30 uploads + 10 deletes = 40 requests, so three users spend exactly the 120 IP tokens. */
    private static final int REQUESTS_PER_SHARED_IP_USER = 40;

    /** Frozen portfolio-bucket clock: never advances, so refill cannot turn an expected 429 into a 2xx. */
    private static final FrozenTimeMeter FROZEN_CLOCK = new FrozenTimeMeter();

    static final class FrozenTimeMeter implements TimeMeter {
        private final AtomicLong nanos = new AtomicLong(1_000_000_000L);

        @Override public long currentTimeNanos() { return nanos.get(); }
        @Override public boolean isWallClockBased() { return false; }
    }

    @TestConfiguration
    static class FrozenClockConfig {
        @Bean
        TimeMeter portfolioFrozenTimeMeter() { return FROZEN_CLOCK; }
    }

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @MockitoBean private R2StorageService r2;

    @Override protected TestRestTemplate restTemplate() { return restTemplate; }
    @Override protected ObjectMapper objectMapper() { return objectMapper; }
    @Override protected PasswordEncoder passwordEncoder() { return passwordEncoder; }

    @BeforeEach
    void stubR2() {
        reset(r2);
        when(r2.isEnabled()).thenReturn(true);
        when(r2.buildPublicUrl(anyString())).thenAnswer(inv -> "https://cdn.example/" + inv.getArgument(0));
        doNothing().when(r2).uploadFile(anyString(), any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), anyString());
        doNothing().when(r2).deleteFile(anyString());
    }

    @Test
    @DisplayName("30 uploads pass, 15 deletes pass (45 tokens), the 46th request is 429 with Retry-After in [1, 20], "
            + "and a second user on the same IP is not throttled")
    void should_throttleOnlyTheSpentUser_when_userBurstExhausted() throws Exception {
        // Arrange
        String token = masterToken("a");
        String otherToken = masterToken("b");
        String ip = "198.51.100.1";
        String otherIp = "198.51.100.2";
        List<UUID> ids = new ArrayList<>();

        // Act
        for (int i = 0; i < PORTFOLIO_CAP; i++) {
            ResponseEntity<String> created = masterUpload(token, ip);
            assertThat(created.getStatusCode()).as("upload %d body=%s", i + 1, created.getBody())
                    .isEqualTo(HttpStatus.CREATED);
            ids.add(UUID.fromString(objectMapper.readTree(created.getBody()).path("data").path("id").asText()));
        }
        for (int i = 0; i < USER_BURST - PORTFOLIO_CAP; i++) {
            ResponseEntity<String> deleted = masterDelete(ids.get(i), token, ip);
            assertThat(deleted.getStatusCode()).as("delete %d body=%s", i + 1, deleted.getBody())
                    .isEqualTo(HttpStatus.NO_CONTENT);
        }
        ResponseEntity<String> throttled = masterUpload(token, ip);
        ResponseEntity<String> otherUser = masterUpload(otherToken, otherIp);

        // Assert
        assertThat(throttled.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        String retryAfter = throttled.getHeaders().getFirst("Retry-After");
        assertThat(retryAfter).matches("\\d+");
        assertThat(Integer.parseInt(retryAfter)).isBetween(1, MAX_RETRY_AFTER_SECONDS);
        assertThat(throttled.getBody()).isEqualTo("{\"error\":\"Too many requests\"}");
        assertThat(otherUser.getStatusCode()).as("second user, same IP, body=%s", otherUser.getBody())
                .isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("INDEPENDENT_MASTER: 30 sequential POST /media/portfolio all return 201 under the production caps")
    void should_acceptThirtyUploads_when_independentMasterUploadsSequentially() throws Exception {
        // Arrange
        String token = masterToken("thirty");
        String ip = "198.51.100.10";

        // Act + Assert
        for (int i = 0; i < PORTFOLIO_CAP; i++) {
            ResponseEntity<String> created = masterUpload(token, ip);
            assertThat(created.getStatusCode()).as("upload %d body=%s", i + 1, created.getBody())
                    .isEqualTo(HttpStatus.CREATED);
        }
    }

    @Test
    @DisplayName("three users behind one IP (each under 45) exhaust the 120 IP backstop; the throttled user still has "
            + "tokens (passes from another IP) until its own 45 bucket runs out - both limits in one chain")
    void should_applyIpBackstopThenUserBucket_when_usersShareOneIp() throws Exception {
        // Arrange
        String sharedIp = "198.51.100.20";
        String otherIp = "198.51.100.21";
        String[] tokens = new String[USERS_BEHIND_ONE_IP];
        List<List<UUID>> mediaIds = new ArrayList<>();
        for (int u = 0; u < USERS_BEHIND_ONE_IP; u++) {
            tokens[u] = masterToken("ip" + u);
            mediaIds.add(new ArrayList<>());
        }

        // Act: 3 x 40 requests from one IP = 120 tokens; every user stays 5 below its own 45
        for (int u = 0; u < USERS_BEHIND_ONE_IP; u++) {
            for (int i = 0; i < PORTFOLIO_CAP; i++) {
                ResponseEntity<String> created = masterUpload(tokens[u], sharedIp);
                assertThat(created.getStatusCode()).as("user %d upload %d body=%s", u, i + 1, created.getBody())
                        .isEqualTo(HttpStatus.CREATED);
                mediaIds.get(u).add(UUID.fromString(
                        objectMapper.readTree(created.getBody()).path("data").path("id").asText()));
            }
            for (int i = 0; i < REQUESTS_PER_SHARED_IP_USER - PORTFOLIO_CAP; i++) {
                ResponseEntity<String> deleted = masterDelete(mediaIds.get(u).get(i), tokens[u], sharedIp);
                assertThat(deleted.getStatusCode()).as("user %d delete %d", u, i + 1)
                        .isEqualTo(HttpStatus.NO_CONTENT);
            }
        }
        UUID next = mediaIds.get(0).get(REQUESTS_PER_SHARED_IP_USER - PORTFOLIO_CAP);
        ResponseEntity<String> ipThrottled = masterDelete(next, tokens[0], sharedIp);
        ResponseEntity<String> otherIpUserBucketTokens = masterDelete(next, tokens[0], otherIp);

        // Assert: the 121st request from the shared IP is refused although user 0 spent only 40 of 45 ...
        assertThat(IP_BURST).isEqualTo(USERS_BEHIND_ONE_IP * REQUESTS_PER_SHARED_IP_USER);
        assertThat(ipThrottled.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(Integer.parseInt(ipThrottled.getHeaders().getFirst("Retry-After")))
                .isBetween(1, MAX_RETRY_AFTER_SECONDS);
        // ... that refusal did not spend a user token (the same user passes from another IP) ...
        assertThat(otherIpUserBucketTokens.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        // ... and from a fresh IP the user's own bucket then bites at 45 (41 + 4 more deletes passed, the next is 429).
        for (int i = 1; i < USER_BURST - REQUESTS_PER_SHARED_IP_USER; i++) {
            ResponseEntity<String> deleted = masterDelete(
                    mediaIds.get(0).get(REQUESTS_PER_SHARED_IP_USER - PORTFOLIO_CAP + i), tokens[0], otherIp);
            assertThat(deleted.getStatusCode()).as("user 0 delete %d from fresh IP", i)
                    .isEqualTo(HttpStatus.NO_CONTENT);
        }
        ResponseEntity<String> userThrottled = masterDelete(UUID.randomUUID(), tokens[0], otherIp);
        assertThat(userThrottled.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("salon owner: 30 POST /salons/{id}/portfolio all pass")
    void should_acceptThirtyUploads_when_salonOwnerUploadsSequentially() throws Exception {
        // Arrange
        String email = "p618-owner-" + System.nanoTime() + "@beautica.test";
        UUID salonId = insertSalon(insertSalonOwner(email), "P618 Salon");
        String token = loginAndGetToken(email);
        HttpHeaders headers = bearerMultipartHeaders(token);
        ClientIpHeaders.set(headers, "198.51.100.30");

        // Act + Assert
        for (int i = 0; i < PORTFOLIO_CAP; i++) {
            ResponseEntity<String> created = restTemplate.exchange("/api/v1/salons/" + salonId + "/portfolio",
                    HttpMethod.POST, new HttpEntity<>(jpegMultipartBody(), headers), String.class);
            assertThat(created.getStatusCode()).as("upload %d body=%s", i + 1, created.getBody())
                    .isEqualTo(HttpStatus.CREATED);
        }
    }

    @Test
    @DisplayName("avatar stays on the 10/min media bucket: 10 pass, the 11th is 429")
    void should_keepOldMediaBucket_when_avatarUploadsExceedTen() throws Exception {
        // Arrange
        String token = masterToken("avatar");
        String ip = "198.51.100.40";

        // Act + Assert
        for (int i = 0; i < 10; i++) {
            ResponseEntity<String> ok = avatarUpload(token, ip);
            assertThat(ok.getStatusCode().is2xxSuccessful()).as("avatar %d body=%s", i + 1, ok.getBody()).isTrue();
        }
        ResponseEntity<String> eleventh = avatarUpload(token, ip);
        assertThat(eleventh.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(Integer.parseInt(eleventh.getHeaders().getFirst("Retry-After"))).isGreaterThanOrEqualTo(1);
    }

    private String masterToken(String tag) throws Exception {
        String email = "p618-" + tag + "-" + System.nanoTime() + "@beautica.test";
        UUID userId = insertUser(email, "INDEPENDENT_MASTER", null);
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, "
                        + "is_active, created_at, updated_at) VALUES (?, ?, NULL, 'INDEPENDENT_MASTER', 0, 0, true, NOW(), NOW())",
                UUID.randomUUID(), userId);
        return loginAndGetToken(email);
    }

    private ResponseEntity<String> masterUpload(String token, String clientIp) {
        HttpHeaders headers = bearerMultipartHeaders(token);
        ClientIpHeaders.set(headers, clientIp);
        return restTemplate.exchange(MASTER_PORTFOLIO_URL, HttpMethod.POST,
                new HttpEntity<>(jpegMultipartBody(), headers), String.class);
    }

    private ResponseEntity<String> masterDelete(UUID mediaId, String token, String clientIp) {
        HttpHeaders headers = authHeaders(token);
        ClientIpHeaders.set(headers, clientIp);
        return restTemplate.exchange(MASTER_PORTFOLIO_URL + "/" + mediaId, HttpMethod.DELETE,
                new HttpEntity<>(headers), String.class);
    }

    private ResponseEntity<String> avatarUpload(String token, String clientIp) {
        HttpHeaders headers = bearerMultipartHeaders(token);
        ClientIpHeaders.set(headers, clientIp);
        return restTemplate.exchange("/api/v1/media/avatar", HttpMethod.POST,
                new HttpEntity<>(jpegMultipartBody(), headers), String.class);
    }
}
