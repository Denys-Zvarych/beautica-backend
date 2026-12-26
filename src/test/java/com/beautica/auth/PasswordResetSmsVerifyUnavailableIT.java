package com.beautica.auth;

import com.beautica.auth.registration.AbstractPhoneIdentityIT;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AUTH-96 / AUTH-12 (S2) — an SMS password-reset verify whose attempt reservation cannot be written (the reserve UPDATE
 * waits on a row lock until the 5 s statement timeout) answers exactly what an unknown number answers, never 503 and
 * never 500 (the rollback-only trap: {@code consumeCode} must declare {@code noRollbackFor}). The code is neither burnt
 * nor counted, so the same code redeems once the lock is released.
 */
@DisplayName("POST /auth/verify-password-reset-otp — reservation unavailable answers the unknown-number decoy (AUTH-96)")
class PasswordResetSmsVerifyUnavailableIT extends AbstractPhoneIdentityIT {

    private static final String FORGOT_URL = "/api/v1/auth/forgot-password";
    private static final String VERIFY_OTP_URL = "/api/v1/auth/verify-password-reset-otp";

    @Value("${spring.datasource.url}")
    private String url;
    @Value("${spring.datasource.username}")
    private String username;
    @Value("${spring.datasource.password}")
    private String password;

    @Test
    @DisplayName("should_answerDecoyThenRedeem_when_otpRowLockedThenReleased")
    void should_answerDecoyThenRedeem_when_otpRowLockedThenReleased() throws SQLException {
        String phone = newPhone();
        UUID userId = seedUser("CLIENT", null, false, phone, null);
        post(FORGOT_URL, Map.of("identifier", phone));
        String code = lastCodeSentTo(phone);
        Long otpId = jdbcTemplate.queryForObject(
                "SELECT id FROM phone_otps WHERE phone = ? AND purpose = 'PASSWORD_RESET'", Long.class, phone);

        ResponseEntity<String> blocked;
        try (Connection holder = DriverManager.getConnection(url, username, password)) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement("SELECT 1 FROM phone_otps WHERE id = ? FOR UPDATE")) {
                lock.setLong(1, otpId);
                lock.execute();
            }
            blocked = post(VERIFY_OTP_URL, Map.of("identifier", phone, "code", code));
            holder.rollback();
        }
        ResponseEntity<String> unknown = post(VERIFY_OTP_URL, Map.of("identifier", newPhone(), "code", code));

        assertThat(blocked.getStatusCode()).as("body: %s", blocked.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(blocked.getStatusCode()).isEqualTo(unknown.getStatusCode());
        assertThat(withoutPerRequestFields(blocked)).isEqualTo(withoutPerRequestFields(unknown));
        assertThat(jdbcTemplate.queryForObject("SELECT password_reset_failed_total FROM users WHERE id = ?",
                Integer.class, userId)).isZero();

        ResponseEntity<String> retry = post(VERIFY_OTP_URL, Map.of("identifier", phone, "code", code));

        assertThat(retry.getStatusCode()).as("body: %s", retry.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(retry).at("/data/resetTicket").asText()).hasSizeGreaterThan(30);
    }

    private ObjectNode withoutPerRequestFields(ResponseEntity<String> response) {
        ObjectNode body = (ObjectNode) json(response).deepCopy();
        body.remove("timestamp");
        body.remove("requestId");
        return body;
    }
}
