package com.beautica.auth.dto;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("LogoutRequest — the refresh token never reaches a log line (B687, D11)")
class LogoutRequestTest {

    @Test
    void should_redactToken_when_toStringCalled() {
        LogoutRequest request = new LogoutRequest("super-secret-refresh-token");

        assertThat(request.toString()).doesNotContain("super-secret-refresh-token");
        assertThat(request.refreshToken()).isEqualTo("super-secret-refresh-token");
    }
}
