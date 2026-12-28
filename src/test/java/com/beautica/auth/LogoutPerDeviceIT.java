package com.beautica.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.beautica.auth.registration.AbstractPhoneIdentityIT;
import com.beautica.support.ClientIpHeaders;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("POST /auth/logout ends this device's session only (B687, D11)")
class LogoutPerDeviceIT extends AbstractPhoneIdentityIT {

    private static final String LOGOUT = "/api/v1/auth/logout";
    private static final String REFRESH = "/api/v1/auth/refresh";
    private static final String ME = "/api/v1/users/me";

    @Value("${app.jwt.secret}")
    private String jwtSecret;

    private record Device(String access, String refresh) {
    }

    private record Owner(UUID id, String email) {
    }

    private Owner owner() {
        String email = newEmail();
        return new Owner(seedUser("CLIENT", email, true, null, null), email);
    }

    private Device login(Owner owner) {
        ResponseEntity<String> response = post(LOGIN_URL, Map.of("identifier", owner.email(), "password", PASSWORD));
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        return new Device(json(response).at("/data/accessToken").asText(),
                json(response).at("/data/refreshToken").asText());
    }

    private ResponseEntity<String> logout(String bearer, String refreshToken) {
        HttpHeaders headers = bearer == null ? new HttpHeaders() : bearer(bearer);
        return post(LOGOUT, Map.of("refreshToken", refreshToken), headers);
    }

    private ResponseEntity<String> logoutRaw(String body, boolean json) {
        HttpHeaders headers = new HttpHeaders();
        if (json) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        ClientIpHeaders.set(headers, clientIp());
        return restTemplate.exchange(LOGOUT, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private int refreshStatus(String refreshToken) {
        return post(REFRESH, Map.of("refreshToken", refreshToken)).getStatusCode().value();
    }

    private int meStatus(String access) {
        return exchangeAs(access, HttpMethod.GET, ME, null).getStatusCode().value();
    }

    private int rows(UUID userId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM refresh_tokens WHERE user_id = ?", Integer.class,
                userId);
    }

    @Test
    void should_keepOtherDevice_when_oneDeviceLogsOut() {
        Owner owner = owner();
        Device a = login(owner);
        Device b = login(owner);

        ResponseEntity<String> response = logout(a.access(), a.refresh());

        assertThat(response.getStatusCode().value()).isEqualTo(204);
        assertThat(refreshStatus(a.refresh())).isEqualTo(401);
        assertThat(meStatus(a.access())).isEqualTo(401);
        assertThat(refreshStatus(b.refresh())).isEqualTo(200);
    }

    @Test
    void should_endWholeChain_when_rotatedTokenSent() {
        Owner owner = owner();
        Device a = login(owner);
        Device b = login(owner);
        ResponseEntity<String> rotated = post(REFRESH, Map.of("refreshToken", a.refresh()));
        String aNext = json(rotated).at("/data/refreshToken").asText();

        assertThat(logout(null, a.refresh()).getStatusCode().value()).isEqualTo(204);

        assertThat(refreshStatus(aNext)).isEqualTo(401);
        assertThat(refreshStatus(b.refresh())).as("no reuse-detection side effect").isEqualTo(200);
    }

    @Test
    void should_deleteFamily_when_refreshTokenExpired() {
        Owner owner = owner();
        Device a = login(owner);
        jdbcTemplate.update("UPDATE refresh_tokens SET expires_at = ? WHERE user_id = ?",
                Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS)), owner.id());

        assertThat(logout(a.access(), a.refresh()).getStatusCode().value()).isEqualTo(204);

        assertThat(rows(owner.id())).isZero();
    }

    @Test
    void should_deleteFamily_when_noBearer() {
        Owner owner = owner();
        Device a = login(owner);

        assertThat(logout(null, a.refresh()).getStatusCode().value()).isEqualTo(204);

        assertThat(rows(owner.id())).isZero();
    }

    @Test
    void should_deleteFamily_when_bearerExpired() {
        Owner owner = owner();
        Device a = login(owner);
        String expired = Jwts.builder().subject(owner.id().toString()).claim("role", "CLIENT")
                .claim("email", owner.email()).id(UUID.randomUUID().toString())
                .issuedAt(Date.from(Instant.now().minus(2, ChronoUnit.DAYS)))
                .expiration(Date.from(Instant.now().minus(1, ChronoUnit.DAYS)))
                .signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8))).compact();

        assertThat(logout(expired, a.refresh()).getStatusCode().value()).isEqualTo(204);

        assertThat(rows(owner.id())).isZero();
    }

    @Test
    void should_endTokenOwnersSession_when_bearerIsAnotherAccount(CapturedOutput output) {
        Owner x = owner();
        Owner y = owner();
        Device ofX = login(x);
        Device ofY = login(y);

        assertThat(logout(ofX.access(), ofY.refresh()).getStatusCode().value()).isEqualTo(204);

        assertThat(rows(y.id())).isZero();
        assertThat(meStatus(ofX.access())).isEqualTo(401);
        assertThat(refreshStatus(ofX.refresh())).isEqualTo(200);
        assertThat(output).contains("logout_foreign_refresh_token");
    }

    @Test
    void should_touchNothing_when_refreshTokenUnknown() {
        Owner owner = owner();
        Device a = login(owner);

        assertThat(logout(a.access(), "never-issued-" + UUID.randomUUID()).getStatusCode().value()).isEqualTo(204);

        assertThat(rows(owner.id())).isOne();
        assertThat(meStatus(a.access())).as("bearer not denylisted").isEqualTo(200);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "{}", "null", "{\"refreshToken\":\"   \"}"})
    void should_return400_when_bodyHasNoToken(String body) {
        Owner owner = owner();
        login(owner);

        assertThat(logoutRaw(body, true).getStatusCode().value()).isEqualTo(400);

        assertThat(rows(owner.id())).isOne();
    }

    @Test
    @DisplayName("no body and no Content-Type (a shipped build) is 400 and revokes nothing")
    void should_return400_when_noBodyAndNoContentType() {
        Owner owner = owner();
        login(owner);

        assertThat(logoutRaw(null, false).getStatusCode().value()).isEqualTo(400);

        assertThat(rows(owner.id())).isOne();
    }

    @Test
    void should_acceptUpTo512Chars() {
        assertThat(logout(null, "a".repeat(512)).getStatusCode().value()).isEqualTo(204);
        assertThat(logout(null, "a".repeat(513)).getStatusCode().value()).isEqualTo(400);
    }
}
