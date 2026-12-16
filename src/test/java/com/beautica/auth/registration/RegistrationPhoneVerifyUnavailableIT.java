package com.beautica.auth.registration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AUTH-96 — a verify whose attempt reservation cannot be written (the reserve UPDATE waits on a row lock held by
 * another transaction until the 5 s statement timeout) answers 503 with the generic message, never INVALID_CODE; the
 * code is neither compared nor burnt, so the same code redeems once the lock is released.
 */
@DisplayName("POST /auth/register/phone/otp/verify — reservation unavailable answers 503 (AUTH-96)")
class RegistrationPhoneVerifyUnavailableIT extends AbstractPhoneIdentityIT {

    /** 5 s statement_timeout on the attempt pool + slack. */
    private static final Duration BOUND = Duration.ofSeconds(10);

    @Value("${spring.datasource.url}")
    private String url;
    @Value("${spring.datasource.username}")
    private String username;
    @Value("${spring.datasource.password}")
    private String password;

    @Test
    @DisplayName("should_return503ThenRedeem_when_otpRowLockedThenReleased")
    void should_return503ThenRedeem_when_otpRowLockedThenReleased() throws SQLException {
        String phone = newPhone();
        sendCode(phone);
        String code = lastCodeSentTo(phone);
        Long otpId = jdbcTemplate.queryForObject("SELECT id FROM phone_otps WHERE phone = ?", Long.class, phone);

        ResponseEntity<String> blocked;
        long elapsedNanos;
        try (Connection holder = DriverManager.getConnection(url, username, password)) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement("SELECT 1 FROM phone_otps WHERE id = ? FOR UPDATE")) {
                lock.setLong(1, otpId);
                lock.execute();
            }
            long start = System.nanoTime();
            blocked = verifyCode(phone, code);
            elapsedNanos = System.nanoTime() - start;
            holder.rollback();
        }

        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(json(blocked).at("/success").asBoolean(true)).isFalse();
        assertThat(json(blocked).at("/message").asText()).isEqualTo("Service temporarily unavailable");
        assertThat(blocked.getBody()).doesNotContain("INVALID_CODE");
        assertThat(Duration.ofNanos(elapsedNanos)).isLessThan(BOUND);

        ResponseEntity<String> retry = verifyCode(phone, code);

        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(retry).at("/data/registrationTicket").asText()).hasSizeGreaterThan(30);
    }
}
