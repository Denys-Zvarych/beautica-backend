package com.beautica.auth.social;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import com.beautica.auth.social.support.OidcTokenFixture;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("POST /auth/social/google — sign-in outcomes, replay guard, inactive, email snapshot (B672)")
class GoogleSignInIT extends AbstractSocialAuthIT {

    @Test
    @DisplayName("a linked identity signs in with AUTH-09 tokens")
    void should_signIn_when_identityLinked() {
        String sub = "g-" + UUID.randomUUID();
        UUID userId = seedAccount("CLIENT", null, false, newPhone(), null);
        linkIdentity(userId, sub, "ann@example.com");

        ResponseEntity<String> response = googleSignIn(googleToken(sub).rs256());

        assertThat200(response);
        JsonNode body = data(response);
        assertThat(body.at("/outcome").asText()).isEqualTo("SIGNED_IN");
        assertThat(body.at("/auth/userId").asText()).isEqualTo(userId.toString());
        assertThat(body.at("/auth/accessToken").asText()).isNotBlank();
        assertThat(body.at("/auth/refreshToken").asText()).isNotBlank();
        assertThat(body.has("socialTicket")).isFalse();
        assertThat(count("SELECT count(*) FROM refresh_tokens WHERE user_id = ?", userId)).isOne();
    }

    @Test
    @DisplayName("an unknown identity is SIGNUP_REQUIRED with a ticket, a suggested name and a masked email")
    void should_returnSignupRequired_when_identityUnknown() {
        String token = googleToken().claim("email", "olena@gmail.com").claim("given_name", "Олена")
                .claim("family_name", "Коваль").rs256();

        ResponseEntity<String> response = googleSignIn(token);

        assertThat200(response);
        JsonNode body = data(response);
        assertThat(body.at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
        assertThat(body.at("/socialTicket").asText()).isNotBlank();
        assertThat(body.at("/suggestedName").asText()).isEqualTo("Олена Коваль");
        assertThat(body.at("/maskedEmail").asText()).isEqualTo("o***@gmail.com");
        assertThat(body.has("auth")).isFalse();
        assertThat(ticketRow(body.at("/socialTicket").asText()))
                .containsEntry("purpose", "SIGNUP").containsEntry("provider", "GOOGLE");
        assertThat(count("SELECT count(*) FROM users")).isZero();
    }

    @Test
    @DisplayName("a verified email equal to a CONFIRMED account email is ACCOUNT_EXISTS, bound to that account")
    void should_returnAccountExists_when_verifiedEmailMatchesConfirmedEmail() {
        String email = "match-" + UUID.randomUUID() + "@example.com";
        UUID owner = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);

        ResponseEntity<String> response = googleSignIn(googleToken().claim("email", email).rs256());

        assertThat200(response);
        JsonNode body = data(response);
        assertThat(body.at("/outcome").asText()).isEqualTo("ACCOUNT_EXISTS");
        assertThat(body.has("suggestedName")).isFalse();
        Map<String, Object> row = ticketRow(body.at("/socialTicket").asText());
        assertThat(row).containsEntry("purpose", "ACCOUNT_EXISTS").containsEntry("matched_user_id", owner);
        assertThat(count("SELECT count(*) FROM user_identity")).isZero();
    }

    @Test
    @DisplayName("the email match ignores case, but a plus-tag variant is a different address")
    void should_matchCaseInsensitively_butNotPlusTag() {
        String local = "case-" + UUID.randomUUID();
        seedAccount("CLIENT", local + "@example.com", true, null, FIXTURE_PASSWORD);

        JsonNode upper = data(googleSignIn(googleToken().claim("email", (local + "@EXAMPLE.com").toUpperCase()).rs256()));
        JsonNode plusTag = data(googleSignIn(googleToken().claim("email", local + "+x@example.com").rs256()));

        assertThat(upper.at("/outcome").asText()).isEqualTo("ACCOUNT_EXISTS");
        assertThat(plusTag.at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
    }

    @Test
    @DisplayName("an unverified Google email, or an unconfirmed account email, is SIGNUP_REQUIRED")
    void should_returnSignupRequired_when_emailUnverifiedOrAccountEmailUnconfirmed() {
        String confirmed = "conf-" + UUID.randomUUID() + "@example.com";
        String unconfirmed = "unconf-" + UUID.randomUUID() + "@example.com";
        seedAccount("CLIENT", confirmed, true, null, FIXTURE_PASSWORD);
        seedAccount("CLIENT", unconfirmed, false, newPhone(), FIXTURE_PASSWORD);

        JsonNode googleUnverified = data(googleSignIn(
                googleToken().claim("email", confirmed).claim("email_verified", false).rs256()));
        JsonNode accountUnconfirmed = data(googleSignIn(googleToken().claim("email", unconfirmed).rs256()));

        assertThat(googleUnverified.at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
        assertThat(accountUnconfirmed.at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
    }

    @Test
    @DisplayName("the same token twice is 401; the replay row lives until exp + 60 s (a replay inside the skew is 401 too)")
    void should_rejectReplay_andKeepRowUntilExpPlusSkew() {
        String sub = "g-" + UUID.randomUUID();
        UUID userId = seedAccount("CLIENT", null, false, newPhone(), null);
        linkIdentity(userId, sub, "ann@example.com");
        String token = googleToken(sub).claim("exp", clock.instant().plusSeconds(120).getEpochSecond()).rs256();

        assertThat200(googleSignIn(token));
        ResponseEntity<String> replay = googleSignIn(token);

        assertThat(replay.getStatusCode().value()).isEqualTo(401);
        assertThat(errorCode(json(replay))).isEqualTo("SOCIAL_TOKEN_INVALID");
        Timestamp expiresAt = jdbcTemplate.queryForObject("SELECT expires_at FROM auth_replay_guard", Timestamp.class);
        assertThat(expiresAt.toInstant()).isEqualTo(clock.instant().plusSeconds(120 + 60));
    }

    @Test
    @DisplayName("a token accepted at exp + 59 s (inside the skew) cannot be replayed at exp + 61 s")
    void should_keepReplayGuardLive_when_replayedInsideSkewWindow() {
        String sub = "g-" + UUID.randomUUID();
        UUID userId = seedAccount("CLIENT", null, false, newPhone(), null);
        linkIdentity(userId, sub, "ann@example.com");
        String token = googleToken(sub).claim("exp", clock.instant().plusSeconds(120).getEpochSecond()).rs256();
        clock.advance(Duration.ofSeconds(120 + 59));
        assertThat200(googleSignIn(token));

        clock.advance(Duration.ofSeconds(2));
        ResponseEntity<String> replay = googleSignIn(token);

        assertThat(replay.getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("an inactive account is refused exactly like password login (401, same body)")
    void should_refuseInactiveAccount_asPasswordLoginDoes() {
        String sub = "g-" + UUID.randomUUID();
        String phone = newPhone();
        UUID userId = seedAccount("CLIENT", null, false, phone, FIXTURE_PASSWORD);
        linkIdentity(userId, sub, "ann@example.com");
        jdbcTemplate.update("UPDATE users SET is_active = false WHERE id = ?", userId);

        ResponseEntity<String> social = googleSignIn(googleToken(sub).rs256());
        ResponseEntity<String> password = post(LOGIN_URL, Map.of("identifier", phone, "password", FIXTURE_PASSWORD));

        assertThat(social.getStatusCode().value()).isEqualTo(401);
        assertThat(social.getStatusCode()).isEqualTo(password.getStatusCode());
        assertThat(json(social).at("/message").asText()).isEqualTo(json(password).at("/message").asText());
        assertThat(count("SELECT count(*) FROM refresh_tokens WHERE user_id = ?", userId)).isZero();
    }

    @Test
    @DisplayName("a changed Google email still finds the account; the snapshot updates and users.email is untouched")
    void should_updateSnapshotOnly_when_googleEmailChanged() {
        String sub = "g-" + UUID.randomUUID();
        UUID userId = seedAccount("CLIENT", null, false, newPhone(), null);
        linkIdentity(userId, sub, "old@example.com");

        ResponseEntity<String> response = googleSignIn(
                googleToken(sub).claim("email", "new@example.com").claim("email_verified", false).rs256());

        assertThat200(response);
        assertThat(data(response).at("/outcome").asText()).isEqualTo("SIGNED_IN");
        Map<String, Object> identity = jdbcTemplate.queryForMap(
                "SELECT email, email_verified, last_login_at FROM user_identity WHERE subject = ?", sub);
        assertThat(identity).containsEntry("email", "new@example.com").containsEntry("email_verified", false);
        assertThat(identity.get("last_login_at")).isNotNull();
        assertThat(jdbcTemplate.queryForObject("SELECT email FROM users WHERE id = ?", String.class, userId)).isNull();
    }

    @Test
    @DisplayName("nobody is created or linked by a sign-in with an unknown identity")
    void should_createNothing_when_signupRequired() {
        googleSignIn(googleToken().claim("email", OidcTokenFixture.GOOGLE_CLIENT_ID + "@x.com").rs256());

        assertThat(count("SELECT count(*) FROM users")).isZero();
        assertThat(count("SELECT count(*) FROM user_identity")).isZero();
    }

    @Test
    @DisplayName("an unchanged snapshot under an hour old writes no identity row; a changed one, or an hour later, does")
    void should_skipIdentityWrite_whenSnapshotUnchangedAndRecent() {
        String sub = "g-" + UUID.randomUUID();
        UUID userId = seedAccount("CLIENT", null, false, newPhone(), null);
        linkIdentity(userId, sub, "same@example.com");
        jdbcTemplate.update("UPDATE user_identity SET last_login_at = ?, updated_at = ? WHERE subject = ?",
                Timestamp.from(clock.instant().minusSeconds(60)), Timestamp.from(clock.instant().minusSeconds(60)), sub);
        Timestamp before = jdbcTemplate.queryForObject("SELECT last_login_at FROM user_identity WHERE subject = ?",
                Timestamp.class, sub);

        googleSignIn(googleToken(sub).claim("email", "same@example.com").rs256());
        Timestamp unchanged = jdbcTemplate.queryForObject("SELECT last_login_at FROM user_identity WHERE subject = ?",
                Timestamp.class, sub);
        googleSignIn(googleToken(sub).claim("email", "changed@example.com").rs256());
        Timestamp afterChange = jdbcTemplate.queryForObject("SELECT last_login_at FROM user_identity WHERE subject = ?",
                Timestamp.class, sub);
        clock.advance(Duration.ofMinutes(61));
        googleSignIn(googleToken(sub).claim("email", "changed@example.com").rs256());
        Timestamp afterHour = jdbcTemplate.queryForObject("SELECT last_login_at FROM user_identity WHERE subject = ?",
                Timestamp.class, sub);

        assertThat(unchanged).isEqualTo(before);
        assertThat(afterChange).isAfter(before);
        assertThat(afterHour).isAfter(afterChange);
    }
}
