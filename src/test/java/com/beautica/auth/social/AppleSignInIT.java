package com.beautica.auth.social;

import com.beautica.auth.social.crypto.SocialTokenCipher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("POST /auth/social/apple — nonce, verification, code exchange, ticket (B674, D1-D4, AUTH-109)")
class AppleSignInIT extends AbstractAppleIT {

    private static String sub() {
        return "apple-" + UUID.randomUUID();
    }

    @Test
    @DisplayName("a nonce is issued, then a token with nonce = sha256(raw) gives SIGNUP_REQUIRED with the names on the ticket")
    void should_returnSignupRequiredWithNames_when_tokenCarriesTheIssuedNonceHash() {
        String sub = sub();
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> response = appleSignIn(appleToken(sub, nonce).rs256(), "code-1", nonce, "Олена", "Коваль");

        assertThat200(response);
        assertThat(data(response).at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
        Map<String, Object> ticket = ticketRow(data(response).at("/socialTicket").asText());
        assertThat(ticket).containsEntry("provider", "APPLE").containsEntry("subject", sub)
                .containsEntry("given_name", "Олена").containsEntry("family_name", "Коваль")
                .containsEntry("purpose", "SIGNUP");
        assertThat(count("SELECT count(*) FROM auth_replay_guard WHERE kind = 'APPLE_NONCE'"))
                .as("the nonce is redeemed (single use)").isZero();
        assertThat(count("SELECT count(*) FROM auth_replay_guard WHERE kind = 'APPLE_ID_TOKEN'"))
                .as("the identity token is remembered (single use)").isOne();
    }

    @Test
    @DisplayName("the code exchange stores an encrypted token: the DB bytes differ from the plain token, open with the subject AAD, carry the client ID")
    void should_storeEncryptedRefreshTokenOnTicket_when_exchangeSucceeds() {
        String sub = sub();

        String ticket = appleSignupTicket(sub, REFRESH_TOKEN);

        byte[] stored = (byte[]) ticketRow(ticket).get("apple_refresh_token_enc");
        assertThat(stored).isNotEqualTo(REFRESH_TOKEN.getBytes(StandardCharsets.UTF_8));
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain(REFRESH_TOKEN);
        assertThat(cipher.open(stored, SocialTokenCipher.aad(SocialProvider.APPLE, sub))).isEqualTo(REFRESH_TOKEN);
        assertThat(ticketRow(ticket)).containsEntry("apple_client_id", CLIENT_ID);
        assertThat(APPLE.tokenForms()).hasSize(1);
        Map<String, String> form = APPLE.tokenForms().get(0);
        assertThat(form).containsEntry("grant_type", "authorization_code").containsEntry("client_id", CLIENT_ID)
                .containsKeys("code", "client_secret");
        assertThat(com.beautica.auth.social.support.AppleWireMockSupport.claimsOf(form.get("client_secret"))
                .at("/sub").asText()).as("client_secret sub = the client ID the code was issued to").isEqualTo(CLIENT_ID);
    }

    @Test
    @DisplayName("a token issued to the 2nd configured bundle ID signs in and the exchange runs as that client ID")
    void should_exchangeAsSecondClientId_when_tokenAudIsTheSecondBundleId() {
        String sub = sub();

        ResponseEntity<String> response = appleSignInOf(sub, CLIENT_ID_2, REFRESH_TOKEN);

        assertThat200(response);
        assertThat(ticketRow(data(response).at("/socialTicket").asText())).containsEntry("apple_client_id", CLIENT_ID_2);
        assertThat(APPLE.tokenForms().get(0)).containsEntry("client_id", CLIENT_ID_2);
    }

    @Test
    @DisplayName("exchange 500: the sign-in still succeeds, the ticket holds no token, and an ERROR is logged with the reason only")
    void should_signInWithoutToken_when_exchangeReturns500(CapturedOutput output) {
        String sub = sub();
        String nonce = issueNonce();
        APPLE.tokenFails(500);

        ResponseEntity<String> response = appleSignIn(appleToken(sub, nonce).rs256(), "code-1", nonce, null, null);

        assertThat200(response);
        assertThat(data(response).at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
        Map<String, Object> ticket = ticketRow(data(response).at("/socialTicket").asText());
        assertThat(ticket.get("apple_refresh_token_enc")).isNull();
        assertThat(ticket.get("apple_client_id")).isNull();
        assertThat(output.getAll()).contains("External call failed service=apple op=token_exchange http=500 reason=http_500")
                .doesNotContain(sub);
    }

    @Test
    @DisplayName("the exchange id_token carries a different sub: treated as a failed exchange, no token kept, ERROR sub_mismatch")
    void should_signInWithoutToken_when_exchangeIdTokenHasAnotherSub(CapturedOutput output) {
        String sub = sub();
        String nonce = issueNonce();
        exchangeReturns("another-" + sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> response = appleSignIn(appleToken(sub, nonce).rs256(), "code-1", nonce, null, null);

        assertThat200(response);
        assertThat(ticketRow(data(response).at("/socialTicket").asText()).get("apple_refresh_token_enc")).isNull();
        assertThat(output.getAll()).contains("op=token_exchange").contains("reason=sub_mismatch");
    }

    @Test
    @DisplayName("a private-relay email is snapshotted on the identity while users.email stays NULL")
    void should_snapshotRelayEmailAndLeaveUserEmailNull_when_registeredWithPrivateRelay() {
        String sub = sub();
        String relay = "x7k2" + UUID.randomUUID().toString().substring(0, 6) + "@privaterelay.appleid.com";
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);
        String social = data(appleSignIn(appleToken(sub, nonce).claim("email", relay).claim("email_verified", "true")
                .claim("is_private_email", "true").rs256(), "code-1", nonce, "Олена", "Коваль")).at("/socialTicket").asText();

        ResponseEntity<String> registered = post(REGISTER_URL, consent(Map.of("socialTicket", social,
                "registrationTicket", ticketFor(newPhone()), "role", "CLIENT", "firstName", "Олена")));

        assertThat(registered.getStatusCode().value()).as(registered.getBody()).isEqualTo(201);
        UUID userId = UUID.fromString(data(registered).at("/userId").asText());
        assertThat(jdbcTemplate.queryForObject("SELECT email FROM users WHERE id = ?", String.class, userId)).isNull();
        Map<String, Object> identity = jdbcTemplate.queryForMap("SELECT * FROM user_identity WHERE user_id = ?", userId);
        assertThat(identity).containsEntry("provider", "APPLE").containsEntry("subject", sub)
                .containsEntry("email", relay).containsEntry("is_private_email", true)
                .containsEntry("apple_client_id", CLIENT_ID);
        assertThat(cipher.open((byte[]) identity.get("apple_refresh_token_enc"),
                SocialTokenCipher.aad(SocialProvider.APPLE, sub))).as("the ticket's token reached the identity")
                .isEqualTo(REFRESH_TOKEN);
    }

    @Test
    @DisplayName("a real verified Apple email equal to a confirmed account email gives ACCOUNT_EXISTS")
    void should_returnAccountExists_when_verifiedRealEmailMatchesConfirmedAccount() {
        String email = newEmail();
        String sub = sub();
        seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> response = appleSignIn(appleToken(sub, nonce).claim("email", email)
                .claim("email_verified", "true").claim("is_private_email", "false").rs256(), "code-1", nonce, null, null);

        assertThat200(response);
        assertThat(data(response).at("/outcome").asText()).isEqualTo("ACCOUNT_EXISTS");
        assertThat(ticketRow(data(response).at("/socialTicket").asText())).containsEntry("purpose", "ACCOUNT_EXISTS");
    }

    @Test
    @DisplayName("a private-relay address never matches a confirmed account email: SIGNUP_REQUIRED")
    void should_returnSignupRequired_when_relayEmailEqualsConfirmedAccountEmail() {
        String email = newEmail();
        String sub = sub();
        seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> response = appleSignIn(appleToken(sub, nonce).claim("email", email)
                .claim("email_verified", "true").claim("is_private_email", "true").rs256(), "code-1", nonce, null, null);

        assertThat200(response);
        assertThat(data(response).at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
    }

    @Test
    @DisplayName("a linked Apple sub signs in (SIGNED_IN) and the new token replaces the stored one")
    void should_signInAndReplaceToken_when_subIsLinked() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, "r-old");

        ResponseEntity<String> response = appleSignInOf(sub, CLIENT_ID, "r-new");

        assertThat200(response);
        assertThat(data(response).at("/outcome").asText()).isEqualTo("SIGNED_IN");
        assertThat(data(response).at("/auth/userId").asText()).isEqualTo(account.id().toString());
        assertThat(cipher.open(identityTokenBytes(sub), SocialTokenCipher.aad(SocialProvider.APPLE, sub)))
                .isEqualTo("r-new");
    }
}
