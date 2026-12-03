package com.beautica.user;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.BookingTestFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** B589 (AUTH-90, D1) — the review flag is DB-only: default false, never in a response, never writable through the API. */
@DisplayName("B589 — users.is_review_account is operator-SQL only")
class UserReviewAccountFlagIT extends AbstractIntegrationTest {

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;

    private BookingTestFixtures fx;

    @BeforeEach
    void setUp() {
        fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
    }

    @Test
    @DisplayName("V273 default: a freshly inserted user is not a review account")
    void should_defaultToFalse_when_userInserted() {
        UUID id = fx.createUser("b589-flag-" + UUID.randomUUID() + "@beautica.test", "CLIENT", null);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT is_review_account FROM users WHERE id = ?", Boolean.class, id)).isFalse();
    }

    @Test
    @DisplayName("GET /users/me never carries the flag, even for a flagged account")
    void should_notExposeFlag_when_flaggedAccountReadsItsProfile() throws Exception {
        String email = "b589-flag-" + UUID.randomUUID() + "@beautica.test";
        UUID id = fx.createUser(email, "CLIENT", null);
        jdbcTemplate.update("UPDATE users SET is_review_account = true WHERE id = ?", id);
        String token = fx.tokenFor(email);

        ResponseEntity<String> resp = restTemplate.exchange("/api/v1/users/me", HttpMethod.GET,
                new HttpEntity<>(fx.bearerHeaders(token)), String.class);

        assertThat(resp.getStatusCode().is2xxSuccessful()).as(resp.getBody()).isTrue();
        assertThat(resp.getBody()).doesNotContainIgnoringCase("review").doesNotContainIgnoringCase("isReviewAccount");
    }

    @Test
    @DisplayName("PATCH /users/me with isReviewAccount:true leaves the column false")
    void should_keepFlagFalse_when_requestCarriesIsReviewAccount() throws Exception {
        String email = "b589-flag-" + UUID.randomUUID() + "@beautica.test";
        UUID id = fx.createUser(email, "CLIENT", null);
        String token = fx.tokenFor(email);

        restTemplate.exchange("/api/v1/users/me", HttpMethod.PATCH,
                new HttpEntity<>("{\"firstName\":\"Ola\",\"isReviewAccount\":true,\"reviewAccount\":true}",
                        fx.bearerHeaders(token)), String.class);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT is_review_account FROM users WHERE id = ?", Boolean.class, id)).isFalse();
    }
}
