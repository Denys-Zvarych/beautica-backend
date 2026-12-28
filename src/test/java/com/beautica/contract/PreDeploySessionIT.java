package com.beautica.contract;

import com.beautica.AbstractIntegrationTest;
import com.beautica.config.TestSecurityConfig;
import com.beautica.support.BookableMasterSeeder;
import com.beautica.support.ClientIpHeaders;
import com.beautica.support.MutableTestClock;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 704 — a session that exists before a deploy still works after it (Boot 3.4.5 baseline).
 *
 * <p><b>How the recorded values were produced.</b> Once, on Boot 3.4.5 / JJWT 0.12.6, by the production
 * {@code JwtTokenProvider} / {@code GuestTokenProvider} built with a test key, {@code Clock.fixed(RECORDED_AT)},
 * access TTL 1 h and refresh TTL 7 d; {@link #REFRESH_HASH} is {@code SecureTokenGenerator#hash} of the refresh
 * token; the {@code WRONG_KEY_*} values are the same calls with a second test key,
 * {@code b704-recorded-jwt-test-key-bbbbbbbbbbbbbbbb}. {@code RECORDED_AT} is far in the future on purpose:
 * {@code @Future} on the guest booking request reads the system clock, both JWT parsers read the injected one.
 * Never regenerate them to make an upgrade green.
 */
@Import({TestSecurityConfig.class, PreDeploySessionIT.RecordedClockConfig.class})
@TestPropertySource(properties = "app.jwt.secret=" + PreDeploySessionIT.RECORDED_KEY)
@DisplayName("Phase 704 — tokens issued before a deploy are still accepted")
class PreDeploySessionIT extends AbstractIntegrationTest {

    static final String RECORDED_KEY = "b704-recorded-jwt-test-key-aaaaaaaaaaaaaaaa";

    private static final Instant RECORDED_AT = Instant.parse("2090-01-02T10:00:00Z");
    private static final Duration ACCESS_TTL = Duration.ofHours(1);
    private static final Duration GUEST_TTL = Duration.ofMinutes(30);
    private static final Duration REFRESH_TTL = Duration.ofDays(7);
    private static final UUID USER_ID = UUID.fromString("7f0c1a2e-0000-4000-8000-000000000704");
    private static final String EMAIL = "recorded-704@beautica.test";
    private static final String GUEST_PHONE = "+380500000704";

    private static final String ACCESS =
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiI3ZjBjMWEyZS0wMDAwLTQwMDAtODAwMC0wMDAwMDAwMDA3MDQiLCJqdGkiOiIyMjlhY2Q4My00Yjg4LTQ4MTItOTdmZC1lNWE3ZDRhOWQxZjAiLCJlbWFpbCI6InJlY29yZGVkLTcwNEBiZWF1dGljYS50ZXN0Iiwicm9sZSI6IkNMSUVOVCIsInR5cGUiOiJhY2Nlc3MiLCJpYXQiOjM3ODcwMzQ0MDAsImV4cCI6Mzc4NzAzODAwMH0.JapeM14i7yQ5yJD_qfK-odyShGmPnM41rBSo39LBqOc";

    private static final String REFRESH =
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiI3ZjBjMWEyZS0wMDAwLTQwMDAtODAwMC0wMDAwMDAwMDA3MDQiLCJqdGkiOiI4NGEwZTZlNi04YjdlLTQ4NDMtODI1ZS0yZTgxMjQ4MTcyYzEiLCJ0eXBlIjoicmVmcmVzaCIsImlhdCI6Mzc4NzAzNDQwMCwiZXhwIjozNzg3NjM5MjAwfQ.UDBu4rO824ntWT6s1o-mQgxKpy8kISGjY3tS_SIBcHU";

    private static final String REFRESH_HASH =
            "ac2fb14e4f69f67e05538e54bd104854632ec9a3c843efe461bc487ffd4841cb";

    private static final String GUEST =
            "eyJhbGciOiJIUzI1NiJ9.eyJqdGkiOiI2NWI5MTFmZC0xNDk3LTQxMDctODMyYS0zOGM3NzQ3ZjMyNDYiLCJzdWIiOiIrMzgwNTAwMDAwNzA0IiwidHlwZSI6IkdVRVNUIiwiaWF0IjozNzg3MDM0NDAwLCJleHAiOjM3ODcwMzYyMDB9.75fw6Iqf-Ps5X2drbRJHmbZREALq7_ZAlIHejSsXFUc";

    private static final String WRONG_KEY_ACCESS =
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiI3ZjBjMWEyZS0wMDAwLTQwMDAtODAwMC0wMDAwMDAwMDA3MDQiLCJqdGkiOiI1MGZkYjY1NS02YjdkLTQyZjQtYjQwOS1iNmUyMTVhZDYyZmUiLCJlbWFpbCI6InJlY29yZGVkLTcwNEBiZWF1dGljYS50ZXN0Iiwicm9sZSI6IkNMSUVOVCIsInR5cGUiOiJhY2Nlc3MiLCJpYXQiOjM3ODcwMzQ0MDAsImV4cCI6Mzc4NzAzODAwMH0.I7SpzCLktB-IKoCgxKavNhxP0fTWVROlvI7LitxtcwM";

    private static final String WRONG_KEY_REFRESH =
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiI3ZjBjMWEyZS0wMDAwLTQwMDAtODAwMC0wMDAwMDAwMDA3MDQiLCJqdGkiOiJhNGU4YjkyOC05ZWI1LTQ4ODgtYTg1Ny05YmQ5YmY4YzcwNjciLCJ0eXBlIjoicmVmcmVzaCIsImlhdCI6Mzc4NzAzNDQwMCwiZXhwIjozNzg3NjM5MjAwfQ.294sBP9G79Z79mRs3qsgVFN020a4aQnpgC6nwn6-4mg";

    private static final String WRONG_KEY_GUEST =
            "eyJhbGciOiJIUzI1NiJ9.eyJqdGkiOiJlYTE2OTBlYi0yN2U5LTQ0NTYtODY2MS1iZDJkYThmNjQwY2UiLCJzdWIiOiIrMzgwNTAwMDAwNzA0IiwidHlwZSI6IkdVRVNUIiwiaWF0IjozNzg3MDM0NDAwLCJleHAiOjM3ODcwMzYyMDB9.v5731gDUj0UFPxF3XVAjRx_6yaRK74sD5BxJqOVKzkI";

    @TestConfiguration
    static class RecordedClockConfig {
        @Bean
        MutableTestClock systemClock() {
            return new MutableTestClock(RECORDED_AT);
        }
    }

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private MutableTestClock clock;

    @BeforeEach
    void seedRecordedUser() {
        clock.set(RECORDED_AT.plusSeconds(60));
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                + "VALUES (?, ?, 'unused-704', 'CLIENT', true, true)", USER_ID, EMAIL);
    }

    // ── access token ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("a recorded access token opens GET /users/me as its user")
    void should_openProtectedEndpoint_when_accessTokenRecorded() throws Exception {
        ResponseEntity<String> response = me(ACCESS);

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(data(response).path("id").asText()).isEqualTo(USER_ID.toString());
    }

    @Test
    @DisplayName("an expired, wrongly signed, refresh-type or guest-type bearer is 401")
    void should_refuse_when_accessTokenExpiredWrongKeyOrWrongType() {
        assertThat(me(WRONG_KEY_ACCESS).getStatusCode()).as("wrong key").isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(me(REFRESH).getStatusCode()).as("refresh token as bearer").isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(me(GUEST).getStatusCode()).as("guest token as bearer").isEqualTo(HttpStatus.UNAUTHORIZED);
        clock.set(RECORDED_AT.plus(ACCESS_TTL).plusSeconds(1));
        assertThat(me(ACCESS).getStatusCode()).as("expired").isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // ── refresh token ────────────────────────────────────────────────────────

    @Test
    @DisplayName("a recorded refresh token with its stored hash gets a new pair that works")
    void should_issueNewPair_when_recordedRefreshTokenStored() throws Exception {
        storeRefresh(REFRESH_HASH);

        ResponseEntity<String> response = refresh(REFRESH);

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        String newAccess = data(response).path("accessToken").asText();
        assertThat(newAccess).isNotBlank().isNotEqualTo(ACCESS);
        assertThat(data(response).path("refreshToken").asText()).isNotBlank().isNotEqualTo(REFRESH);
        assertThat(me(newAccess).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("an expired row, an unknown (other-key) token and an access token are refused by /auth/refresh")
    void should_refuse_when_refreshExpiredWrongKeyOrWrongType() throws Exception {
        storeRefresh(REFRESH_HASH);

        assertRefreshRefused(WRONG_KEY_REFRESH);
        assertRefreshRefused(ACCESS);
        clock.set(RECORDED_AT.plus(REFRESH_TTL).plusSeconds(1));
        assertRefreshRefused(REFRESH);
    }

    @Test
    @DisplayName("today /auth/refresh never parses the JWT: a past-exp token with a live row still gets a new pair")
    void should_issueNewPair_when_jwtExpiredButStoredRowStillValid() {
        storeRefresh(REFRESH_HASH, RECORDED_AT.plus(REFRESH_TTL).plus(Duration.ofDays(2)));
        clock.set(RECORDED_AT.plus(REFRESH_TTL).plus(Duration.ofDays(1)));

        assertThat(refresh(REFRESH).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ── guest token ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("a recorded guest token creates a guest booking")
    void should_createBooking_when_guestTokenRecorded() {
        GuestLink link = guestLink();

        ResponseEntity<String> response = book(link, GUEST);

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(bookings()).isOne();
    }

    @Test
    @DisplayName("an expired, wrongly signed, access-type or refresh-type guest token is 401 and books nothing")
    void should_refuse_when_guestTokenExpiredWrongKeyOrWrongType() {
        GuestLink link = guestLink();

        assertThat(book(link, WRONG_KEY_GUEST).getStatusCode()).as("wrong key").isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(book(link, ACCESS).getStatusCode()).as("access token").isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(book(link, REFRESH).getStatusCode()).as("refresh token").isEqualTo(HttpStatus.UNAUTHORIZED);
        clock.set(RECORDED_AT.plus(GUEST_TTL).plusSeconds(1));
        assertThat(book(link, GUEST).getStatusCode()).as("expired").isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(bookings()).isZero();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private record GuestLink(String slug, UUID masterServiceId) {
    }

    private GuestLink guestLink() {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, first_name, last_name, is_active, "
                + "email_verified) VALUES (?, ?, 'unused-704', 'INDEPENDENT_MASTER', 'Марія', 'Левченко', true, true)",
                userId, "m704-" + userId + "@beautica.test");
        UUID masterId = UUID.randomUUID();
        String slug = "recorded-704-" + Long.toString(System.nanoTime(), 36);
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, is_active, booking_slug, "
                + "created_at, updated_at) VALUES (?, ?, NULL, 'INDEPENDENT_MASTER', true, ?, NOW(), NOW())",
                masterId, userId, slug);
        UUID definition = BookableMasterSeeder.assignNewIndependentService(jdbcTemplate, masterId);
        BookableMasterSeeder.seedUsableSchedule(jdbcTemplate, masterId, LocalDate.of(2090, 1, 1));
        UUID masterServiceId = jdbcTemplate.queryForObject(
                "SELECT id FROM master_services WHERE service_def_id = ?", UUID.class, definition);
        return new GuestLink(slug, masterServiceId);
    }

    private ResponseEntity<String> book(GuestLink link, String token) {
        String body = "{\"serviceId\":\"" + link.masterServiceId() + "\",\"startsAt\":\""
                + OffsetDateTime.parse("2090-01-09T12:00:00+02:00") + "\",\"name\":\"Олена\",\"surname\":\"Коваль\","
                + "\"privacyAccepted\":true,\"privacyPolicyVersion\":\"2026-10-20\"}";
        HttpHeaders headers = headers(token);
        return restTemplate.exchange("/api/v1/book/" + link.slug() + "/booking", HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
    }

    private int bookings() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM bookings", Integer.class);
    }

    private HttpHeaders headers(String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        var random = java.util.concurrent.ThreadLocalRandom.current();
        ClientIpHeaders.set(headers, "10." + random.nextInt(1, 255) + "." + random.nextInt(1, 255) + "."
                + random.nextInt(1, 255));
        return headers;
    }

    private ResponseEntity<String> me(String bearer) {
        return restTemplate.exchange("/api/v1/users/me", HttpMethod.GET, new HttpEntity<>(headers(bearer)),
                String.class);
    }

    private ResponseEntity<String> refresh(String token) {
        return restTemplate.exchange("/api/v1/auth/refresh", HttpMethod.POST,
                new HttpEntity<>(Map.of("refreshToken", token), headers(null)), String.class);
    }

    /** Every 401 from the refresh endpoint carries the same generic text, so the three causes look alike. */
    private void assertRefreshRefused(String token) throws Exception {
        ResponseEntity<String> response = refresh(token);
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(objectMapper.readTree(response.getBody()).path("message").asText())
                .isEqualTo("Request could not be completed");
    }

    private JsonNode data(ResponseEntity<String> response) throws Exception {
        return objectMapper.readTree(response.getBody()).path("data");
    }

    private void storeRefresh(String hash) {
        storeRefresh(hash, RECORDED_AT.plus(REFRESH_TTL));
    }

    private void storeRefresh(String hash, Instant expiresAt) {
        jdbcTemplate.update("INSERT INTO refresh_tokens (id, token, user_id, expires_at, is_revoked, family_id, "
                + "created_at, updated_at) VALUES (?, ?, ?, ?, false, ?, NOW(), NOW())",
                UUID.randomUUID(), hash, USER_ID, java.sql.Timestamp.from(expiresAt), UUID.randomUUID());
    }
}
