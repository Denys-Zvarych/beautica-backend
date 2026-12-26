package com.beautica.auth.social;

import com.beautica.auth.social.crypto.SocialTokenCipher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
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

    @Autowired
    private MeterRegistry meterRegistry;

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
        double ok = exchangeCount("ok");

        String ticket = appleSignupTicket(sub, REFRESH_TOKEN);

        assertThat(exchangeCount("ok") - ok).isEqualTo(1);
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
        assertThat(output.getAll()).contains("apple_code_exchange_failed reason=http_500")
                .doesNotContain(sub);
    }

    @Test
    @DisplayName("the exchange id_token carries a different sub: treated as a failed exchange, no token kept, WARN sub_mismatch")
    void should_signInWithoutToken_when_exchangeIdTokenHasAnotherSub(CapturedOutput output) {
        String sub = sub();
        String nonce = issueNonce();
        exchangeReturns("another-" + sub, CLIENT_ID, REFRESH_TOKEN);
        double before = exchangeCount("sub_mismatch");

        ResponseEntity<String> response = appleSignIn(appleToken(sub, nonce).rs256(), "code-1", nonce, null, null);

        assertThat200(response);
        assertThat(ticketRow(data(response).at("/socialTicket").asText()).get("apple_refresh_token_enc")).isNull();
        assertThat(output.getAll()).contains("apple_code_exchange_failed reason=sub_mismatch");
        assertThat(exchangeCount("sub_mismatch") - before).isEqualTo(1);
    }

    @Test
    @DisplayName("a private-relay email is snapshotted on the identity and becomes the notifications email (B689)")
    void should_snapshotAndAdoptRelayEmail_when_registeredWithPrivateRelay() {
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
        assertThat(jdbcTemplate.queryForMap("SELECT email, email_source FROM users WHERE id = ?", userId))
                .containsEntry("email", relay).containsEntry("email_source", "APPLE");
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

    // ── B687 (D6, D7): the exchange failure never blocks sign-in, and is counted ───────────────

    private double exchangeCount(String result) {
        var counter = meterRegistry.find("apple.code_exchange").tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private ResponseEntity<String> signInWithCode(String sub, String nonce, String code) {
        return appleSignIn(appleToken(sub, nonce).rs256(), code, nonce, null, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"no_refresh_token", "invalid_id_token", "blank_code", "timeout"})
    void should_signInWithoutToken_when_exchangeFails(String failure, CapturedOutput output) {
        String sub = sub();
        String nonce = issueNonce();
        String code = "code-1";
        String result = "failed";
        switch (failure) {
            case "no_refresh_token" -> {
                APPLE.tokenReturnsWithoutRefreshToken(exchangeIdToken(sub, CLIENT_ID));
                result = "no_refresh_token";
            }
            case "invalid_id_token" -> APPLE.tokenReturns("not-a-jwt", REFRESH_TOKEN);
            case "blank_code" -> {
                code = "  ";
                result = "no_code";
            }
            default -> APPLE.tokenHangs(6_000);
        }
        double before = exchangeCount(result);

        ResponseEntity<String> response = signInWithCode(sub, nonce, code);

        assertThat200(response);
        assertThat(ticketRow(data(response).at("/socialTicket").asText()).get("apple_refresh_token_enc")).isNull();
        assertThat(exchangeCount(result) - before).isEqualTo(1);
        if (!failure.equals("blank_code")) {
            assertThat(output.getAll().lines().filter(l -> l.contains("apple_code_exchange_failed")))
                    .singleElement().satisfies(line -> assertThat(line).contains("reason=").doesNotContain(sub)
                            .doesNotContain("code-1"));
        }
    }

    @Test
    @DisplayName("link-login of an Apple ACCOUNT_EXISTS ticket carries the sealed refresh token to the identity")
    void should_moveSealedTokenToIdentity_when_appleLinkLogin() {
        String email = newEmail();
        String sub = sub();
        UUID userId = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);
        String ticket = data(appleSignIn(appleToken(sub, nonce).claim("email", email).claim("email_verified", "true")
                .claim("is_private_email", "false").rs256(), "code-1", nonce, null, null)).at("/socialTicket").asText();

        ResponseEntity<String> linked = post(LINK_LOGIN_URL,
                Map.of("socialTicket", ticket, "identifier", email, "password", FIXTURE_PASSWORD));

        assertThat200(linked);
        assertThat(identityCount(userId)).isOne();
        assertThat(cipher.open(identityTokenBytes(sub), SocialTokenCipher.aad(SocialProvider.APPLE, sub)))
                .isEqualTo(REFRESH_TOKEN);
    }

    // ── B687 (D9): Apple names are clamped to 100 code points ───────────────

    @ParameterizedTest
    @ValueSource(strings = {"a", "\uD83D\uDE00"})
    void should_clampNameTo100CodePoints_when_appleNameTooLong(String hundredth) {
        String sub = sub();
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);
        String given = "x".repeat(99) + hundredth + "y";

        String ticket = data(appleSignIn(appleToken(sub, nonce).rs256(), "code-1", nonce, given, "Koval"))
                .at("/socialTicket").asText();

        assertThat((String) ticketRow(ticket).get("given_name")).isEqualTo("x".repeat(99) + hundredth);
    }

    @Test
    @DisplayName("accepting an invite with an Apple ticket moves the sealed refresh token to the identity")
    void should_moveSealedTokenToIdentity_when_appleInviteAccept() {
        Invite invite = seedInvite();
        String sub = sub();
        Map<String, Object> body = new java.util.HashMap<>(consent(Map.of("token", invite.rawToken(),
                "firstName", "Олена", "lastName", "Коваль", "registrationTicket", ticketFor(invite.phone()),
                "socialTicket", appleSignupTicket(sub, REFRESH_TOKEN))));

        assertThat(post("/api/v1/auth/invite/accept", body).getStatusCode().value()).isIn(200, 201);

        assertThat(cipher.open(identityTokenBytes(sub), SocialTokenCipher.aad(SocialProvider.APPLE, sub)))
                .isEqualTo(REFRESH_TOKEN);
    }

    @Test
    @DisplayName("Settings Apple link: masked identity in the response and one SECURITY_IDENTITY_LINKED notice (B687, B-Q10)")
    void should_recordMaskedNotice_when_appleLinkedInSettings() {
        Account account = passwordAccount("CLIENT");
        String sub = sub();

        ResponseEntity<String> response = linkApple(account.accessToken(), sub, CLIENT_ID, REFRESH_TOKEN,
                FIXTURE_PASSWORD);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        assertThat(response.getBody()).contains("APPLE").contains("***@privaterelay.appleid.com").doesNotContain(sub);
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_IDENTITY_LINKED'", account.id())).isOne();
    }

    @Test
    @DisplayName("Apple keys unavailable: sign-in and link are 503 + Retry-After and consume nothing (B687, B-Q4)")
    void should_return503_when_appleKeysUnavailable() {
        Account account = passwordAccount("CLIENT");
        String sub = sub();
        String nonce = issueNonce();
        APPLE.jwksFails();

        ResponseEntity<String> signIn = appleSignIn(appleToken(sub, nonce).rs256(), "code-1", nonce, null, null);
        ResponseEntity<String> link = linkApple(account.accessToken(), sub, CLIENT_ID, REFRESH_TOKEN,
                FIXTURE_PASSWORD);

        assertThat(signIn.getStatusCode().value()).isEqualTo(503);
        assertThat(signIn.getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(link.getStatusCode().value()).isEqualTo(503);
        assertThat(count("SELECT count(*) FROM social_signup_ticket")).isZero();
        assertThat(identityCount(account.id())).isZero();
        assertThat(count("SELECT count(*) FROM auth_replay_guard WHERE kind = 'APPLE_NONCE'")).isPositive();
    }
}
