package com.beautica.contract;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.Role;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.catalog.admin.HeldTransactionRace;
import com.beautica.common.exception.GlobalExceptionHandler;
import com.beautica.config.TestSecurityConfig;
import com.beautica.review.dto.CreateClientReviewRequest;
import com.beautica.review.service.ClientReviewService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 704 — a duplicate that passes the exists-check and reaches {@code uq_client_reviews_booking} is matched by
 * constraint name: the conflict text, not the handler's data-integrity one. Write #1 is held uncommitted, so write #2
 * cannot see it and fails on the index.
 */
@Import(TestSecurityConfig.class)
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("Phase 704 — a duplicate key is answered by its constraint name")
class DuplicateKeyBaselineIT extends AbstractIntegrationTest {

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ClientReviewService clientReviewService;

    @Test
    @DisplayName("ClientReviewService: two ratings of one booking race → 409 conflict text, one row")
    void should_return409Conflict_when_secondRatingHitsUniqueConstraint() throws Exception {
        BookingTestFixtures fixtures =
                new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        String email = "b704-rater-" + UUID.randomUUID() + "@beautica.test";
        UUID masterId = fixtures.createIndependentMaster(email);
        UUID serviceId = fixtures.createIndependentMasterService(masterId);
        UUID clientId = fixtures.createUser("b704-rated-" + UUID.randomUUID() + "@beautica.test", "CLIENT", null);
        UUID userId = jdbcTemplate.queryForObject("SELECT user_id FROM masters WHERE id = ?", UUID.class, masterId);
        UUID bookingId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, status, starts_at, "
                + "ends_at, price_at_booking, duration_minutes_at_booking, buffer_minutes_at_booking, booking_source, "
                + "created_at, updated_at) VALUES (?, ?, ?, ?, 'COMPLETED', NOW() - interval '2 days', "
                + "NOW() - interval '2 days' + interval '1 hour', 500.00, 60, 0, 'APP', NOW(), NOW())",
                bookingId, clientId, masterId, serviceId);
        String token = fixtures.tokenFor(email);
        CreateClientReviewRequest request = new CreateClientReviewRequest(bookingId, 4, null);

        ResponseEntity<String> response = new HeldTransactionRace(transactionManager, jdbcTemplate).run(
                () -> createAs(userId, request),
                () -> restTemplate.exchange("/api/v1/client-reviews", HttpMethod.POST,
                        new HttpEntity<>(request, fixtures.bearerHeaders(token)), String.class));

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(objectMapper.readTree(response.getBody()).path("message").asText())
                .isEqualTo(GlobalExceptionHandler.GENERIC_CONFLICT_MESSAGE);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM client_reviews WHERE booking_id = ?",
                Integer.class, bookingId)).isEqualTo(1);
    }

    /** The held write runs on the race's own thread, so it needs its own authentication for the authz re-check. */
    private void createAs(UUID userId, CreateClientReviewRequest request) {
        var authentication = new UsernamePasswordAuthenticationToken(
                userId, null, List.of(new SimpleGrantedAuthority("ROLE_" + Role.INDEPENDENT_MASTER.name())));
        authentication.setDetails(userId);
        SecurityContextHolder.getContext().setAuthentication(authentication);
        try {
            clientReviewService.create(userId, request);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
