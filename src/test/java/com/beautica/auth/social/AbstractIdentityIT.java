package com.beautica.auth.social;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import com.beautica.support.ClientIpHeaders;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.beautica.user.User;
import com.fasterxml.jackson.databind.JsonNode;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * B673 shared helpers for the sign-in-methods ITs ({@code /users/me/identities}): signed-in accounts with and without a
 * password, and the three calls. Builds on {@link AbstractSocialAuthIT} (Google ON, WireMock JWKS, mutable clock).
 */
abstract class AbstractIdentityIT extends AbstractSocialAuthIT {

    protected static final String IDENTITIES_URL = "/api/v1/users/me/identities";
    protected static final String LINK_URL = IDENTITIES_URL + "/google";
    protected static final String ME_URL = "/api/v1/users/me";
    protected static final String FEED_URL = "/api/v1/notifications";
    protected static final String FORGOT_URL = "/api/v1/auth/forgot-password";
    protected static final String VERIFY_OTP_URL = "/api/v1/auth/verify-password-reset-otp";
    protected static final String RESET_URL = "/api/v1/auth/reset-password";
    protected static final String CHANGE_OTP_URL = ME_URL + "/change-password/request-otp";
    /** The provider email every {@link #passwordGoogleAccount} Google identity carries, and how the notices mask it. */
    protected static final String RESET_GOOGLE_EMAIL = "olena.k@gmail.com";
    protected static final String RESET_GOOGLE_EMAIL_MASKED = "o***@gmail.com";
    protected static final String NEW_PASSWORD = "N3w!Passw0rd#x";

    /** A signed-in account: id, access token, the Google sub it was seeded with (null when none). */
    protected record Account(UUID id, String accessToken, String sub, String email) {
    }

    /** A password account (email login) with no identity, signed in. */
    protected Account passwordAccount(String role) {
        String email = newEmail();
        UUID id = seedAccount(role, email, true, null, FIXTURE_PASSWORD);
        return new Account(id, accessToken(email), null, email);
    }

    /** A password account with Google linked, signed in by password. */
    protected Account passwordAndGoogleAccount() {
        Account account = passwordAccount("CLIENT");
        String sub = "g-" + UUID.randomUUID();
        linkIdentity(account.id(), sub, "pw-" + UUID.randomUUID() + "@gmail.com");
        return new Account(account.id(), account.accessToken(), sub, account.email());
    }

    /** A no-password account whose only method is Google, signed in with that Google identity. */
    protected Account googleOnlyAccount() {
        return googleOnlyAccount("CLIENT");
    }

    /** As {@link #googleOnlyAccount()} for any of the 5 roles. */
    protected Account googleOnlyAccount(String role) {
        UUID id = seedAccount(role, null, false, newPhone(), null);
        String sub = "g-" + UUID.randomUUID();
        linkIdentity(id, sub, "only-" + UUID.randomUUID() + "@gmail.com");
        return new Account(id, googleAccessToken(sub), sub, null);
    }

    protected String googleAccessToken(String sub) {
        ResponseEntity<String> response = googleSignIn(freshToken(sub));
        assertThat200(response);
        return data(response).at("/auth/accessToken").asText();
    }

    protected ResponseEntity<String> list(String token) {
        return exchangeAs(token, HttpMethod.GET, IDENTITIES_URL, null);
    }

    protected ResponseEntity<String> link(String token, String idToken, String currentPassword,
                                          Map<String, String> reauthToken) {
        Map<String, Object> body = new HashMap<>();
        body.put("idToken", idToken);
        if (currentPassword != null) {
            body.put("currentPassword", currentPassword);
        }
        if (reauthToken != null) {
            body.put("reauthToken", reauthToken);
        }
        return postAs(token, LINK_URL, body);
    }

    /** As {@link #link} from client address {@code ip}: another network, so another per-network bucket and lockout. */
    protected ResponseEntity<String> linkFrom(String ip, String token, String idToken, String currentPassword) {
        HttpHeaders headers = bearer(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ClientIpHeaders.set(headers, ip);
        try {
            return restTemplate.postForEntity(LINK_URL, new HttpEntity<>(objectMapper.writeValueAsString(
                    Map.of("idToken", idToken, "currentPassword", currentPassword)), headers), String.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    protected ResponseEntity<String> unlink(String token, String provider, String currentPassword,
                                            Map<String, String> reauthToken) {
        Map<String, Object> body = new HashMap<>();
        if (currentPassword != null) {
            body.put("currentPassword", currentPassword);
        }
        if (reauthToken != null) {
            body.put("reauthToken", reauthToken);
        }
        return postAs(token, IDENTITIES_URL + "/" + provider + "/unlink", body);
    }

    /** As {@link #unlink} but from client address {@code ip} (another network). */
    protected ResponseEntity<String> unlinkFrom(String ip, String token, String provider, String currentPassword) {
        HttpHeaders headers = bearer(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ClientIpHeaders.set(headers, ip);
        try {
            return restTemplate.postForEntity(IDENTITIES_URL + "/" + provider + "/unlink",
                    new HttpEntity<>(objectMapper.writeValueAsString(Map.of("currentPassword", currentPassword)),
                            headers), String.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    protected static Map<String, String> googleReauth(String token) {
        return Map.of("provider", "GOOGLE", "token", token);
    }

    protected int identityCount(UUID userId) {
        return count("SELECT count(*) FROM user_identity WHERE user_id = ?", userId);
    }

    // ── B673 QA helpers: Apple fixture rows, reset / create-password chain, feed ─────────────────────────────

    protected void linkAppleIdentity(UUID userId, String sub, String email) {
        jdbcTemplate.update("INSERT INTO user_identity (id, user_id, provider, subject, email, email_verified, "
                        + "created_at, updated_at) VALUES (?, ?, 'APPLE', ?, ?, true, now() + interval '1 second', now())",
                UUID.randomUUID(), userId, sub, email);
    }

    /** B689 — as above with the relay switch and an explicit link time (D19 orders by it). */
    protected void linkAppleIdentity(UUID userId, String sub, String email, boolean relayDisabled, Instant createdAt) {
        jdbcTemplate.update("INSERT INTO user_identity (id, user_id, provider, subject, email, email_verified, "
                        + "email_relay_disabled, created_at, updated_at) VALUES (?, ?, 'APPLE', ?, ?, true, ?, ?, ?)",
                UUID.randomUUID(), userId, sub, email, relayDisabled, java.sql.Timestamp.from(createdAt),
                java.sql.Timestamp.from(createdAt));
    }

    /** A no-password account (verified phone) holding a Google AND an Apple identity, signed in through Google. */
    protected Account googleAndAppleAccount() {
        UUID id = seedAccount("CLIENT", null, false, newPhone(), null);
        String sub = "g-" + UUID.randomUUID();
        linkIdentity(id, sub, "ga-" + UUID.randomUUID() + "@gmail.com");
        linkAppleIdentity(id, "a-" + UUID.randomUUID(), "ap-" + UUID.randomUUID() + "@privaterelay.appleid.com");
        return new Account(id, googleAccessToken(sub), sub, null);
    }

    /** A signed-in password account with a verified phone and (optionally) a confirmed email, Google linked. */
    protected record ResetAccount(UUID id, String phone, String email, String googleSub, String googleEmail,
                                  String accessToken, String refreshToken) {
        String loginIdentifier() {
            return email != null ? email : phone;
        }
    }

    protected ResetAccount passwordGoogleAccount(boolean withConfirmedEmail) {
        String phone = newPhone();
        String email = withConfirmedEmail ? newEmail() : null;
        UUID id = seedAccount("CLIENT", email, withConfirmedEmail, phone, FIXTURE_PASSWORD);
        String sub = "g-" + UUID.randomUUID();
        String googleEmail = RESET_GOOGLE_EMAIL;
        linkIdentity(id, sub, googleEmail);
        ResponseEntity<String> login = post(LOGIN_URL, Map.of("identifier", email != null ? email : phone,
                "password", FIXTURE_PASSWORD));
        assertThat(login.getStatusCode().value()).as(login.getBody()).isEqualTo(200);
        return new ResetAccount(id, phone, email, sub, googleEmail, json(login).at("/data/accessToken").asText(),
                json(login).at("/data/refreshToken").asText());
    }

    /** The reset / create-password code, by SMS to {@code phone} or (email channel) the captured mail. */
    protected String resetCode(String phone, boolean byEmail) {
        if (!byEmail) {
            return lastCodeSentTo(phone);
        }
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendPasswordResetOtpEmail(any(User.class), code.capture());
        return code.getValue();
    }

    /** verify-password-reset-otp → the single-use reset ticket. */
    protected String verifyResetCode(String identifier, String code) {
        ResponseEntity<String> verified = post(VERIFY_OTP_URL, Map.of("identifier", identifier, "code", code));
        assertThat(verified.getStatusCode().value()).as("verify body: %s", verified.getBody()).isEqualTo(200);
        return json(verified).at("/data/resetTicket").asText();
    }

    /** Forgot-password (public) → code → verify; returns the reset ticket. */
    protected String forgotTicket(String identifier, String phone, boolean byEmail) {
        assertThat(post(FORGOT_URL, Map.of("identifier", identifier)).getStatusCode().value()).isEqualTo(200);
        return verifyResetCode(identifier, resetCode(phone, byEmail));
    }

    protected ResponseEntity<String> resetPassword(String ticket, String newPassword) {
        return post(RESET_URL, Map.of("resetTicket", ticket, "newPassword", newPassword));
    }

    /** All feed rows of {@code token}'s owner (first page, newest first). */
    protected List<JsonNode> feed(String token) {
        ResponseEntity<String> response = exchangeAs(token, HttpMethod.GET, FEED_URL + "?size=50", null);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        List<JsonNode> rows = new ArrayList<>();
        json(response).get("data").forEach(rows::add);
        return rows;
    }

    /** The one {@code SECURITY_PASSWORD_RESET} feed row. */
    protected JsonNode resetNotice(String token) {
        List<JsonNode> notices = feed(token).stream()
                .filter(row -> "SECURITY_PASSWORD_RESET".equals(row.at("/type").asText())).toList();
        assertThat(notices).as("exactly one reset notice in the feed").hasSize(1);
        return notices.get(0);
    }

    protected ResponseEntity<String> me(String token) {
        return exchangeAs(token, HttpMethod.GET, ME_URL, null);
    }

    protected int refreshTokenRows(UUID userId) {
        return count("SELECT count(*) FROM refresh_tokens WHERE user_id = ?", userId);
    }

    protected boolean hasPasswordHash(UUID userId) {
        return count("SELECT count(*) FROM users WHERE id = ? AND password_hash IS NOT NULL AND password_hash <> ''",
                userId) == 1;
    }
}
