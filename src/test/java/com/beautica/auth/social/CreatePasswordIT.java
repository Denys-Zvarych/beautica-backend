package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B673 (D4, AUTH-107, AUTH-15, AUTH-11, R-BQ23) — «Створити пароль» on a no-password account reuses the change-password
 * chain unchanged: {@code request-otp} → verify → {@code reset-password}. The code goes to the confirmed email, else
 * SMS to the verified phone. Creating the password keeps the linked identities.
 */
@DisplayName("create password on a no-password account — AUTH-15 chain, AUTH-11 rules (B673, D4)")
class CreatePasswordIT extends AbstractIdentityIT {

    private static final String SMS = "SMS";
    private static final String EMAIL = "EMAIL";

    /** A no-password Google account on the channel's contact, signed in through Google. */
    private record Fixture(UUID id, String identifier, String phone, String sub, String access, boolean byEmail) {
    }

    private Fixture noPasswordAccount(String channel) {
        boolean byEmail = EMAIL.equals(channel);
        String phone = byEmail ? null : newPhone();
        String email = byEmail ? newEmail() : null;
        UUID id = seedAccount("CLIENT", email, byEmail, phone, null);
        String sub = "g-" + UUID.randomUUID();
        linkIdentity(id, sub, "np-" + UUID.randomUUID() + "@gmail.com");
        return new Fixture(id, byEmail ? email : phone, phone, sub, googleAccessToken(sub), byEmail);
    }

    /** request-otp → verify; returns the reset ticket. */
    private String ticketFor(Fixture account) {
        ResponseEntity<String> requested = postAs(account.access(), CHANGE_OTP_URL, Map.of());
        assertThat(requested.getStatusCode().value()).as(requested.getBody()).isEqualTo(200);
        return verifyResetCode(account.identifier(), resetCode(account.phone(), account.byEmail()));
    }

    @ParameterizedTest(name = "channel {0}")
    @ValueSource(strings = {SMS, EMAIL})
    @DisplayName("request-otp → verify → reset-password writes the first password: hasPassword=true, password login works, Google sign-in still works")
    void should_createPassword_when_chainRunOnNoPasswordAccount(String channel) {
        Fixture account = noPasswordAccount(channel);
        assertThat(json(me(account.access())).at("/data/hasPassword").asBoolean()).as("before").isFalse();
        String ticket = ticketFor(account);
        clock.advance(Duration.ofSeconds(5));

        ResponseEntity<String> reset = resetPassword(ticket, NEW_PASSWORD);

        assertThat(reset.getStatusCode().value()).as(reset.getBody()).isEqualTo(200);
        ResponseEntity<String> login = post(LOGIN_URL, Map.of("identifier", account.identifier(), "password", NEW_PASSWORD));
        assertThat(login.getStatusCode().value()).as(login.getBody()).isEqualTo(200);
        assertThat(json(me(json(login).at("/data/accessToken").asText())).at("/data/hasPassword").asBoolean())
                .as("after").isTrue();
        ResponseEntity<String> signIn = googleSignIn(freshToken(account.sub()));
        assertThat(data(signIn).at("/outcome").asText()).isEqualTo("SIGNED_IN");
        assertThat(data(signIn).at("/auth/userId").asText()).isEqualTo(account.id().toString());
        assertThat(identityCount(account.id())).as("a signed-in creation keeps identities").isOne();
    }

    @Test
    @DisplayName("AUTH-15 pinned: creating the password ends every session — refresh tokens deleted, the pre-creation access token is 401 (the app must sign in again)")
    void should_endEverySession_when_passwordCreated() {
        Fixture account = noPasswordAccount(SMS);
        String refreshBefore = jdbcTemplate.queryForObject(
                "SELECT count(*)::text FROM refresh_tokens WHERE user_id = ?", String.class, account.id());
        String ticket = ticketFor(account);
        clock.advance(Duration.ofSeconds(5));

        ResponseEntity<String> reset = resetPassword(ticket, NEW_PASSWORD);

        assertThat(refreshBefore).isEqualTo("1");
        assertThat(reset.getStatusCode().value()).isEqualTo(200);
        assertThat(refreshTokenRows(account.id())).isZero();
        assertThat(me(account.access()).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("AUTH-11: 7 chars, no digit, no upper-case, a denylisted password and 129 chars are 400 and write nothing")
    void should_refuseWeakPasswords_when_creating() {
        Fixture account = noPasswordAccount(SMS);
        String ticket = ticketFor(account);

        for (String weak : new String[]{"Abcde1x", "Abcdefgh", "abcdefg1", "Password1", "Password123", "A1" + "b".repeat(127)}) {
            ResponseEntity<String> response = resetPassword(ticket, weak);

            assertThat(response.getStatusCode().value()).as("password of %d chars: %s", weak.length(), response.getBody())
                    .isEqualTo(400);
        }
        assertThat(hasPasswordHash(account.id())).isFalse();
        ResponseEntity<String> valid = resetPassword(ticket, NEW_PASSWORD);
        assertThat(valid.getStatusCode().value()).as("the ticket survived the refusals").isEqualTo(200);
    }

    @ParameterizedTest(name = "{0} chars")
    @ValueSource(ints = {8, 72})
    @DisplayName("AUTH-11 boundaries: exactly 8 characters (and 72, BCrypt's byte limit) are accepted, and the password logs in")
    void should_acceptBoundaryLengths_when_creating(int length) {
        Fixture account = noPasswordAccount(SMS);
        String password = "A1" + "b".repeat(length - 2);
        String ticket = ticketFor(account);

        ResponseEntity<String> reset = resetPassword(ticket, password);

        assertThat(reset.getStatusCode().value()).as(reset.getBody()).isEqualTo(200);
        assertThat(password).hasSize(length);
        ResponseEntity<String> login = post(LOGIN_URL, Map.of("identifier", account.identifier(), "password", password));
        assertThat(login.getStatusCode().value()).as(login.getBody()).isEqualTo(200);
    }

    @Test
    @DisplayName("AUTH-11 (Q-M1): a password of exactly 72 UTF-8 bytes (36 Cyrillic letters) is accepted and logs in")
    void should_accept72Bytes_when_creating() {
        Fixture account = noPasswordAccount(SMS);
        String password = "A1" + "б".repeat(35);
        String ticket = ticketFor(account);

        ResponseEntity<String> reset = resetPassword(ticket, password);

        assertThat(password.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(72);
        assertThat(reset.getStatusCode().value()).as(reset.getBody()).isEqualTo(200);
        ResponseEntity<String> login = post(LOGIN_URL, Map.of("identifier", account.identifier(), "password", password));
        assertThat(login.getStatusCode().value()).as(login.getBody()).isEqualTo(200);
    }

    static Stream<Arguments> tooLongPasswords() {
        return Stream.of(
                Arguments.of("ASCII", "A1" + "b".repeat(71)),
                Arguments.of("Cyrillic", "A1" + "б".repeat(35) + "x"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("tooLongPasswords")
    @DisplayName("AUTH-11 (Q-M1): 73 bytes (ASCII, and Cyrillic) is a 400 validation error, never a 500, and writes nothing")
    void should_reject73Bytes_with400_when_creating(String kind, String tooLong) {
        Fixture account = noPasswordAccount(SMS);
        String ticket = ticketFor(account);

        ResponseEntity<String> response = resetPassword(ticket, tooLong);

        assertThat(tooLong.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(73);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(400);
        assertThat(response.getBody()).contains("newPassword");
        assertThat(hasPasswordHash(account.id())).isFalse();
    }
}
