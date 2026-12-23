package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Apple sign-in negative matrix — one 401, nothing consumed except where noted (B674, D1, R-BQ26)")
class AppleNonceNegativeIT extends AbstractAppleIT {

    private static String sub() {
        return "apple-" + UUID.randomUUID();
    }

    private void assertRejected(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).as("body: %s", response.getBody()).isEqualTo(401);
        assertThat(errorCode(json(response))).isEqualTo("SOCIAL_TOKEN_INVALID");
        assertThat(count("SELECT count(*) FROM social_signup_ticket")).as("no ticket written").isZero();
        assertThat(count("SELECT count(*) FROM auth_replay_guard WHERE kind = 'APPLE_ID_TOKEN'"))
                .as("a rejected token is not remembered").isZero();
    }

    private int liveNonces() {
        return count("SELECT count(*) FROM auth_replay_guard WHERE kind = 'APPLE_NONCE'");
    }

    @Test
    @DisplayName("rawNonce missing: 401, and the issued nonce stays redeemable")
    void should_return401AndKeepNonce_when_rawNonceMissing() {
        String nonce = issueNonce();

        ResponseEntity<String> response = appleSignIn(appleToken(sub(), nonce).rs256(), "code-1", null, null, null);

        assertRejected(response);
        assertThat(liveNonces()).isOne();
    }

    @Test
    @DisplayName("a nonce the server never issued: 401")
    void should_return401_when_nonceNeverIssued() {
        String neverIssued = "never-issued-" + UUID.randomUUID();

        ResponseEntity<String> response = appleSignIn(appleToken(sub(), neverIssued).rs256(), "code-1", neverIssued,
                null, null);

        assertRejected(response);
    }

    @Test
    @DisplayName("a nonce redeemed at 10:01 is expired: 401 (token minted fresh at that moment)")
    void should_return401_when_nonceRedeemedAfterTenMinutes() {
        String nonce = issueNonce();
        clock.advance(Duration.ofMinutes(10).plusSeconds(1));

        ResponseEntity<String> response = appleSignIn(appleToken(sub(), nonce).rs256(), "code-1", nonce, null, null);

        assertRejected(response);
    }

    @Test
    @DisplayName("a nonce redeemed at 9:59 is still valid (boundary control)")
    void should_accept_when_nonceRedeemedJustBeforeTenMinutes() {
        String nonce = issueNonce();
        clock.advance(Duration.ofMinutes(9).plusSeconds(59));
        String sub = sub();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> response = appleSignIn(appleToken(sub, nonce).rs256(), "code-1", nonce, null, null);

        assertThat200(response);
    }

    @Test
    @DisplayName("the raw value sent as the hash (token nonce = raw): 401 and the nonce is not consumed")
    void should_return401AndKeepNonce_when_rawSentAsTheHash() {
        String nonce = issueNonce();

        ResponseEntity<String> response = appleSignIn(
                appleToken(sub(), nonce).claim("nonce", nonce).rs256(), "code-1", nonce, null, null);

        assertRejected(response);
        assertThat(liveNonces()).as("verification precedes the redeem").isOne();
    }

    @Test
    @DisplayName("the hash sent as the raw value (rawNonce = sha256(raw)): 401 and the nonce is not consumed")
    void should_return401AndKeepNonce_when_hashSentAsTheRaw() {
        String nonce = issueNonce();

        ResponseEntity<String> response = appleSignIn(appleToken(sub(), nonce).rs256(), "code-1", sha256Hex(nonce),
                null, null);

        assertRejected(response);
        assertThat(liveNonces()).isOne();
    }

    @Test
    @DisplayName("two parallel uses of one nonce with two different valid tokens: exactly one success")
    void should_succeedExactlyOnce_when_oneNonceUsedInParallel() throws Exception {
        String nonce = issueNonce();
        exchangeReturns("unused", CLIENT_ID, REFRESH_TOKEN);
        List<Callable<ResponseEntity<String>>> calls = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String token = appleToken(sub(), nonce).claim("jti", UUID.randomUUID().toString()).rs256();
            calls.add(() -> appleSignIn(token, "code-1", nonce, null, null));
        }

        List<ResponseEntity<String>> responses = together(calls);

        assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 200).count()).isOne();
        assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 401).count()).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM social_signup_ticket")).isOne();
    }

    @Test
    @DisplayName("the same identity token twice: the second is 401 and only one ticket exists")
    void should_return401_when_sameIdentityTokenSentTwice() {
        String sub = sub();
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);
        String token = appleToken(sub, nonce).rs256();
        assertThat200(appleSignIn(token, "code-1", nonce, null, null));

        ResponseEntity<String> replay = appleSignIn(token, "code-1", nonce, null, null);

        assertThat(replay.getStatusCode().value()).isEqualTo(401);
        assertThat(errorCode(json(replay))).isEqualTo("SOCIAL_TOKEN_INVALID");
        assertThat(count("SELECT count(*) FROM social_signup_ticket")).isOne();
    }

    @Test
    @DisplayName("a token with a wrong aud: 401 and the nonce is not consumed")
    void should_return401AndKeepNonce_when_audienceIsNotOurs() {
        String nonce = issueNonce();

        ResponseEntity<String> response = appleSignIn(appleToken(sub(), nonce).claim("aud", "com.other.app").rs256(),
                "code-1", nonce, null, null);

        assertRejected(response);
        assertThat(liveNonces()).isOne();
    }

    @Test
    @DisplayName("email_verified / is_private_email sent as strings \"true\" are read as true")
    void should_readStringFlagsAsTrue_when_appleSendsStrings() {
        String sub = sub();
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> response = appleSignIn(appleToken(sub, nonce).claim("email_verified", "true")
                .claim("is_private_email", "true").rs256(), "code-1", nonce, null, null);

        assertThat200(response);
        assertThat(ticketRow(data(response).at("/socialTicket").asText()))
                .containsEntry("email_verified", true).containsEntry("is_private_email", true);
    }

    @Test
    @DisplayName("email_verified / is_private_email sent as strings \"false\" are read as false")
    void should_readStringFlagsAsFalse_when_appleSendsFalseStrings() {
        String sub = sub();
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> response = appleSignIn(appleToken(sub, nonce).claim("email_verified", "false")
                .claim("is_private_email", "false").rs256(), "code-1", nonce, null, null);

        assertThat200(response);
        assertThat(ticketRow(data(response).at("/socialTicket").asText()))
                .containsEntry("email_verified", false).containsEntry("is_private_email", false);
    }

    @Test
    @DisplayName("email_verified / is_private_email sent as JSON booleans are read the same way")
    void should_readBooleanFlags_when_appleSendsBooleans() {
        String sub = sub();
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> response = appleSignIn(appleToken(sub, nonce).claim("email_verified", true)
                .claim("is_private_email", false).rs256(), "code-1", nonce, null, null);

        assertThat200(response);
        assertThat(ticketRow(data(response).at("/socialTicket").asText()))
                .containsEntry("email_verified", true).containsEntry("is_private_email", false);
    }

    @Test
    @DisplayName("DV6: a missing rawNonce on /users/me/identities/apple is the B673 bad-token 400, same body as any other bad token")
    void should_return400BadToken_when_rawNonceMissingOnLink() {
        Account account = passwordAccount("CLIENT");
        String sub = sub();
        String nonce = issueNonce();
        Map<String, Object> noNonce = new HashMap<>();
        noNonce.put("identityToken", appleToken(sub, nonce).rs256());
        noNonce.put("authorizationCode", "code-1");
        noNonce.put("currentPassword", FIXTURE_PASSWORD);
        Map<String, Object> garbage = new HashMap<>();
        garbage.put("identityToken", "not-a-jwt");
        garbage.put("rawNonce", nonce);
        garbage.put("currentPassword", FIXTURE_PASSWORD);

        ResponseEntity<String> missing = postAs(account.accessToken(), APPLE_LINK_URL, noNonce);
        ResponseEntity<String> bad = postAs(account.accessToken(), APPLE_LINK_URL, garbage);

        assertThat(missing.getStatusCode().value()).as(missing.getBody()).isEqualTo(400);
        assertThat(errorCode(json(missing))).isEqualTo("SOCIAL_TOKEN_INVALID");
        assertThat(bad.getStatusCode().value()).isEqualTo(400);
        assertThat(json(missing).at("/message").asText()).isEqualTo(json(bad).at("/message").asText());
        assertThat(identityCount(account.id())).isZero();
        assertThat(liveNonces()).as("nothing consumed").isOne();
    }

    // ── B682: each refusal is counted with its reason ───────────────

    @org.springframework.beans.factory.annotation.Autowired
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    private double rejected(String reason) {
        var counter = meterRegistry.find("social.token.rejected").tags("reason", reason, "route", "PUBLIC").counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("unknown client is AUD, missing raw nonce NONCE_MISSING, reused nonce NONCE_REPLAY")
    void should_countReason_when_appleTokenRefused() {
        double aud = rejected("AUD");
        double missing = rejected("NONCE_MISSING");
        double replay = rejected("NONCE_REPLAY");
        String nonce = issueNonce();

        appleSignIn(appleToken(sub(), nonce).claim("aud", "someone-else").rs256(), "code-1", nonce, null, null);
        appleSignIn(appleToken(sub(), nonce).rs256(), "code-1", null, null, null);
        String used = issueNonce();
        String s = sub();
        exchangeReturns(s, CLIENT_ID, REFRESH_TOKEN);
        assertThat200(appleSignIn(appleToken(s, used).rs256(), "code-1", used, null, null));
        appleSignIn(appleToken(sub(), used).rs256(), "code-1", used, null, null);

        assertThat(rejected("AUD") - aud).isEqualTo(1);
        assertThat(rejected("NONCE_MISSING") - missing).isEqualTo(1);
        assertThat(rejected("NONCE_REPLAY") - replay).isEqualTo(1);
    }
}
